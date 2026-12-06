"""
SafeHer+ - Anomaly / Fall Detection Model Trainer
--------------------------------------------------
Trains an Isolation Forest on synthetic accelerometer + gyroscope
readings (magnitude, jerk, rotation rate) to flag abnormal movement
patterns (falls, sudden impacts, struggle motion) vs normal walking/
sitting/running.

Run:
    python train_model.py

Produces:
    model.joblib   - trained IsolationForest + scaler
"""
import numpy as np
import pandas as pd
from sklearn.ensemble import IsolationForest
from sklearn.preprocessing import StandardScaler
import joblib

RNG = np.random.default_rng(42)
N_NORMAL = 4000
N_ANOMALY = 200


def make_normal(n):
    """Simulate normal daily activity: walking, sitting, running."""
    accel_mag = RNG.normal(9.8, 1.2, n).clip(4, 16)          # m/s^2, gravity + small motion
    jerk = RNG.normal(2.0, 1.0, n).clip(0, 8)                 # rate of change of accel
    gyro_mag = RNG.normal(1.0, 0.6, n).clip(0, 4)             # rad/s
    step_freq = RNG.normal(1.8, 0.4, n).clip(0, 3)            # steps/sec
    return pd.DataFrame({
        "accel_mag": accel_mag,
        "jerk": jerk,
        "gyro_mag": gyro_mag,
        "step_freq": step_freq,
    })


def make_anomaly(n):
    """Simulate falls / sudden impacts / struggle (violent, erratic motion)."""
    accel_mag = RNG.normal(22, 6, n).clip(14, 40)
    jerk = RNG.normal(14, 5, n).clip(6, 30)
    gyro_mag = RNG.normal(6, 2.5, n).clip(3, 14)
    step_freq = RNG.normal(0.3, 0.5, n).clip(0, 3)
    return pd.DataFrame({
        "accel_mag": accel_mag,
        "jerk": jerk,
        "gyro_mag": gyro_mag,
        "step_freq": step_freq,
    })


def main():
    normal = make_normal(N_NORMAL)
    anomaly = make_anomaly(N_ANOMALY)
    df = pd.concat([normal, anomaly], ignore_index=True)

    scaler = StandardScaler()
    X = scaler.fit_transform(df.values)

    # contamination ~ expected proportion of anomalies in training data
    contamination = N_ANOMALY / (N_NORMAL + N_ANOMALY)
    clf = IsolationForest(
        n_estimators=200,
        contamination=contamination,
        random_state=42,
    )
    clf.fit(X)

    preds = clf.predict(X)  # -1 = anomaly, 1 = normal
    detected_anomaly_rate = (preds[-N_ANOMALY:] == -1).mean()
    false_alarm_rate = (preds[:N_NORMAL] == -1).mean()

    print(f"Trained on {len(df)} samples "
          f"({N_NORMAL} normal / {N_ANOMALY} anomaly)")
    print(f"Recall on synthetic falls/impacts : {detected_anomaly_rate:.2%}")
    print(f"False alarm rate on normal motion  : {false_alarm_rate:.2%}")

    joblib.dump({"model": clf, "scaler": scaler,
                 "features": list(df.columns)}, "model.joblib")
    print("Saved model.joblib")


if __name__ == "__main__":
    main()
