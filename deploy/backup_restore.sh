#!/bin/bash
# ==============================================================================
# SafeHer+ Database Backup & Recovery Automation Script
# ==============================================================================
# Supports both PostgreSQL (production) and SQLite (development/staging).
# ==============================================================================

set -euo pipefail

BACKUP_DIR="${BACKUP_DIR:-/opt/safeher/backups}"
TIMESTAMP="$(date +'%Y%m%d_%H%M%S')"
DATABASE_URL="${SAFEHER_DATABASE_URL:-sqlite:///./safeher.db}"

mkdir -p "$BACKUP_DIR"

backup() {
    echo "[INFO] Initiating SafeHer+ database backup at $(date -u)..."
    
    if [[ "$DATABASE_URL" == sqlite://* ]]; then
        DB_PATH="${DATABASE_URL#sqlite:///}"
        TARGET_FILE="$BACKUP_DIR/safeher_backup_${TIMESTAMP}.sqlite.gz"
        echo "[INFO] SQLite detected: Backing up $DB_PATH..."
        
        # Use sqlite3 .backup or atomic copy
        if command -v sqlite3 >/dev/null 2>&1; then
            sqlite3 "$DB_PATH" ".backup '$BACKUP_DIR/temp_${TIMESTAMP}.sqlite'"
            gzip -9 -c "$BACKUP_DIR/temp_${TIMESTAMP}.sqlite" > "$TARGET_FILE"
            rm -f "$BACKUP_DIR/temp_${TIMESTAMP}.sqlite"
        else
            gzip -9 -c "$DB_PATH" > "$TARGET_FILE"
        fi
        echo "[SUCCESS] SQLite backup saved to: $TARGET_FILE"
        
    elif [[ "$DATABASE_URL" == postgresql://* ]]; then
        TARGET_FILE="$BACKUP_DIR/safeher_pg_backup_${TIMESTAMP}.sql.gz"
        echo "[INFO] PostgreSQL detected: Executing pg_dump..."
        pg_dump "$DATABASE_URL" | gzip -9 > "$TARGET_FILE"
        echo "[SUCCESS] PostgreSQL backup saved to: $TARGET_FILE"
    else
        echo "[ERROR] Unsupported database scheme in SAFEHER_DATABASE_URL: $DATABASE_URL"
        exit 1
    fi
}

restore() {
    RESTORE_FILE="${1:-}"
    if [[ -z "$RESTORE_FILE" || ! -f "$RESTORE_FILE" ]]; then
        echo "Usage: $0 restore <backup_file.gz>"
        exit 1
    fi

    echo "[WARNING] Restoring database from $RESTORE_FILE will overwrite existing state!"
    read -p "Are you sure you want to proceed? (yes/no): " CONFIRM
    if [[ "$CONFIRM" != "yes" ]]; then
        echo "Restore cancelled."
        exit 0
    fi

    if [[ "$RESTORE_FILE" == *.sqlite.gz ]]; then
        DB_PATH="${DATABASE_URL#sqlite:///}"
        echo "[INFO] Restoring SQLite database to $DB_PATH..."
        gunzip -c "$RESTORE_FILE" > "$DB_PATH"
        echo "[SUCCESS] SQLite restore complete."
    elif [[ "$RESTORE_FILE" == *.sql.gz ]]; then
        echo "[INFO] Restoring PostgreSQL database from $RESTORE_FILE..."
        gunzip -c "$RESTORE_FILE" | psql "$DATABASE_URL"
        echo "[SUCCESS] PostgreSQL restore complete."
    else
        echo "[ERROR] Unrecognized backup archive format: $RESTORE_FILE"
        exit 1
    fi
}

case "${1:-backup}" in
    backup)
        backup
        ;;
    restore)
        restore "${2:-}"
        ;;
    *)
        echo "Usage: $0 {backup|restore <file>}"
        exit 1
        ;;
esac

