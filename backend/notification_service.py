"""
SafeHer+ Notification Service
------------------------------
Supports Firebase Cloud Messaging (FCM) push notifications to Android devices.
Gracefully falls back to a simulated mock/log logger when Firebase credentials
(GOOGLE_APPLICATION_CREDENTIALS or FIREBASE_CREDENTIALS_PATH) are not configured.
"""
import os
import logging
from typing import Dict, Any, List, Optional, Tuple
from datetime import datetime

logger = logging.getLogger("safeher.notifications")
logging.basicConfig(level=logging.INFO)

firebase_initialized = False
firebase_messaging = None

cred_path = os.getenv("FIREBASE_CREDENTIALS_PATH") or os.getenv("GOOGLE_APPLICATION_CREDENTIALS")
if cred_path and os.path.exists(cred_path):
    try:
        import firebase_admin
        from firebase_admin import credentials, messaging
        cred = credentials.Certificate(cred_path)
        firebase_admin.initialize_app(cred)
        firebase_initialized = True
        firebase_messaging = messaging
        logger.info(f"Firebase Admin SDK successfully initialized from {cred_path}")
    except Exception as e:
        logger.warning(f"Failed to initialize Firebase Admin SDK: {e}. Falling back to mock notifier.")
else:
    logger.info("No Firebase credentials provided. SafeHer NotificationService running in simulated Mock/Log mode.")


def _sanitize_log_data(data: Optional[Dict[str, str]]) -> Dict[str, str]:
    if not data:
        return {}
    sanitized = {}
    for k, v in data.items():
        if k.lower() in ("lat", "lng", "latitude", "longitude"):
            try:
                # Coarsely round coordinates to protect real-time exact geolocation privacy in logs
                sanitized[k] = f"{float(v):.2f}***"
            except Exception:
                sanitized[k] = "***"
        elif any(s in k.lower() for s in ("token", "secret", "password", "key", "auth")):
            sanitized[k] = "***REDACTED***"
        else:
            sanitized[k] = str(v)
    return sanitized


class NotificationService:
    @staticmethod
    def is_fcm_live() -> bool:
        return firebase_initialized and firebase_messaging is not None

    @classmethod
    def send_multicast(cls, tokens: List[str], title: str, body: str, data: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
        """
        Send notification payload to multiple FCM device tokens.
        If FCM is not configured, logs delivery simulation and returns success stats.
        """
        if not tokens:
            return {"success_count": 0, "failure_count": 0, "status": "no_tokens"}

        clean_data = {str(k): str(v) for k, v in (data or {}).items()}

        if cls.is_fcm_live():
            try:
                message = firebase_messaging.MulticastMessage(
                    notification=firebase_messaging.Notification(title=title, body=body),
                    data=clean_data,
                    tokens=tokens,
                )
                response = firebase_messaging.send_multicast(message)
                logger.info(f"[FCM Real] Delivered to {response.success_count}/{len(tokens)} tokens. Failures: {response.failure_count}")
                return {
                    "success_count": response.success_count,
                    "failure_count": response.failure_count,
                    "status": "delivered_fcm"
                }
            except Exception as e:
                logger.error(f"[FCM Real Error] Multicast failed: {e}")
                return {"success_count": 0, "failure_count": len(tokens), "error": str(e), "status": "fcm_error"}

        # Simulated fallback mode
        sanitized_log_data = _sanitize_log_data(clean_data)
        for token in tokens:
            masked = f"{token[:8]}...{token[-4:]}" if len(token) > 12 else token
            logger.info(f"[FCM Sim/Mock] Sending to token={masked} | Title='{title}' | Body='{body}' | Data={sanitized_log_data}")

        return {
            "success_count": len(tokens),
            "failure_count": 0,
            "status": "simulated_success"
        }

    # Cooldown and deduplication tracking
    # Key: (user_id, alert_type) -> {"time": datetime, "level": str, "score": float, "lat": float, "lng": float}
    _cooldown_cache: Dict[Tuple[int, str], Dict[str, Any]] = {}

    @classmethod
    def reset_cooldowns_for_testing(cls):
        """Clears the cooldown cache for test isolation."""
        cls._cooldown_cache.clear()

    @classmethod
    def check_and_update_cooldown(
        cls,
        user_id: int,
        alert_type: str,
        level: str,
        score: float,
        lat: Optional[float] = None,
        lng: Optional[float] = None,
        cooldown_seconds: int = 120
    ) -> Tuple[bool, str]:
        """
        Deduplication and cooldown policy:
        - EMERGENCY alerts (e.g. SOS) are NEVER suppressed.
        - RISK_ALERT: suppressed if within cooldown_seconds UNLESS:
            1. Risk escalated from HIGH to CRITICAL, or
            2. Score increased significantly (>= +0.15), or
            3. Significant spatial movement (> 500m).
        - JOURNEY_DEVIATION: suppressed if within cooldown_seconds.
        Returns: (should_suppress: bool, reason: str)
        """
        if alert_type == "EMERGENCY":
            return False, "emergency_always_dispatched"

        now = datetime.utcnow()
        key = (user_id, alert_type)
        prev = cls._cooldown_cache.get(key)

        if prev is not None:
            elapsed = (now - prev["time"]).total_seconds()
            if elapsed < cooldown_seconds:
                # Check for genuine escalation
                prev_score = prev.get("score", 0.0)
                prev_level = prev.get("level", "")
                if level == "CRITICAL" and prev_level != "CRITICAL":
                    cls._cooldown_cache[key] = {"time": now, "level": level, "score": score, "lat": lat, "lng": lng}
                    return False, "escalation_to_critical_bypass"
                if score >= prev_score + 0.15:
                    cls._cooldown_cache[key] = {"time": now, "level": level, "score": score, "lat": lat, "lng": lng}
                    return False, "score_spike_bypass"

                # Check for significant spatial movement (> 500m)
                if lat is not None and lng is not None and prev.get("lat") is not None and prev.get("lng") is not None:
                    try:
                        from main import haversine_m
                        dist = haversine_m(lat, lng, prev["lat"], prev["lng"])
                        if dist >= 500.0:
                            cls._cooldown_cache[key] = {"time": now, "level": level, "score": score, "lat": lat, "lng": lng}
                            return False, "relocation_bypass"
                    except Exception:
                        pass

                # Suppress as duplicate/cooldown active
                logger.info(f"Notification suppressed for user {user_id} [{alert_type}]: cooldown active ({elapsed:.1f}s / {cooldown_seconds}s)")
                return True, "cooldown_suppressed"

        # Not suppressed: record this dispatch
        cls._cooldown_cache[key] = {
            "time": now,
            "level": level,
            "score": score,
            "lat": lat,
            "lng": lng
        }
        return False, "dispatched"

    @classmethod
    def notify_user_devices(cls, db, user_id: int, title: str, body: str, data: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
        """
        Fetch registered active device tokens for the user and send notification.
        """
        from main import DeviceToken
        tokens = [row.token for row in db.query(DeviceToken).filter(DeviceToken.user_id == user_id).all()]
        if not tokens:
            logger.info(f"No device tokens registered for user_id={user_id}. Notification skipped.")
            return {"success_count": 0, "failure_count": 0, "status": "no_devices_registered"}

        return cls.send_multicast(tokens, title, body, data)

    @classmethod
    def send_emergency_sos_broadcast(
        cls,
        db,
        user,
        alert,
        tracking_url: Optional[str] = None,
        google_maps_url: Optional[str] = None,
    ) -> Dict[str, Any]:
        """
        Dispatches emergency alert to user's registered devices and guardian contacts.
        Emergency alerts are life-critical and never suppressed by cooldowns.
        """
        # Always record/refresh emergency dispatch without suppression
        cls.check_and_update_cooldown(user.id, "EMERGENCY", "CRITICAL", 1.0, alert.lat, alert.lng)

        coords_text = (
            f"{alert.lat:.4f}, {alert.lng:.4f}"
            if (alert.lat is not None and alert.lng is not None)
            else "unavailable"
        )
        title = "EMERGENCY: SafeHer+ SOS Triggered"
        link_suffix = f" Live track: {tracking_url}" if tracking_url else ""
        body = f"SOS from {user.name} at {coords_text}. Reason: {alert.reason}.{link_suffix}"
        data = {
            "type": "EMERGENCY",
            "alert_id": str(alert.id),
            "user_id": str(user.id),
            "user_name": str(user.name),
            "lat": str(alert.lat if alert.lat is not None else ""),
            "lng": str(alert.lng if alert.lng is not None else ""),
            "reason": str(alert.reason or "manual"),
            "tracking_url": str(tracking_url or ""),
            "google_maps_url": str(google_maps_url or ""),
            "timestamp": str(alert.timestamp.isoformat() if hasattr(alert.timestamp, 'isoformat') else alert.timestamp)
        }
        return cls.notify_user_devices(db, user.id, title, body, data)

    @classmethod
    def send_risk_elevation_alert(cls, db, user, assessment_result: dict, lat: float, lng: float) -> Dict[str, Any]:
        """
        Dispatches high/critical risk warning to user devices with cooldown deduplication.
        """
        level = assessment_result.get("risk_level", "HIGH_RISK")
        score = assessment_result.get("risk_score", 0.0)

        should_suppress, reason = cls.check_and_update_cooldown(
            user_id=user.id,
            alert_type="RISK_ALERT",
            level=level,
            score=score,
            lat=lat,
            lng=lng,
            cooldown_seconds=120
        )
        if should_suppress:
            return {
                "success_count": 0,
                "failure_count": 0,
                "status": "suppressed_cooldown",
                "reason": reason
            }

        title = f"SafeHer Alert: {level.replace('_', ' ').title()}"
        body = f"Elevated safety risk detected ({score:.2f}). Tap to review safety actions."
        data = {
            "type": "RISK_ALERT",
            "risk_level": str(level),
            "risk_score": str(score),
            "lat": str(lat),
            "lng": str(lng),
            "explanation": str(assessment_result.get("explanation", ""))
        }
        return cls.notify_user_devices(db, user.id, title, body, data)

    @classmethod
    def send_journey_deviation_alert(cls, db, user, journey_id: int, deviation_m: float) -> Dict[str, Any]:
        """
        Dispatches journey deviation notification with cooldown deduplication.
        """
        should_suppress, reason = cls.check_and_update_cooldown(
            user_id=user.id,
            alert_type="JOURNEY_DEVIATION",
            level="ELEVATED",
            score=min(1.0, deviation_m / 500.0),
            cooldown_seconds=180
        )
        if should_suppress:
            return {
                "success_count": 0,
                "failure_count": 0,
                "status": "suppressed_cooldown",
                "reason": reason
            }

        title = "SafeHer Journey Warning"
        body = f"You are {int(deviation_m)}m away from your intended route. Are you safe?"
        data = {
            "type": "JOURNEY_DEVIATION",
            "journey_id": str(journey_id),
            "deviation_m": str(int(deviation_m)),
            "timestamp": datetime.utcnow().isoformat()
        }
        return cls.notify_user_devices(db, user.id, title, body, data)
