#!/bin/sh
# Mo phong cronjob backup DB: chay ~3 giay roi TAT. Prometheus (scrape 15s) khong kip cao.
# => Truoc khi tat, job tu PUSH ket qua len Pushgateway.
PUSHGATEWAY=${PUSHGATEWAY:-http://localhost:9091}
START=$(date +%s)
echo "Backup dang chay..."; sleep 3
END=$(date +%s)

cat <<METRICS | curl -s --data-binary @- "$PUSHGATEWAY/metrics/job/db_backup/instance/db01"
# TYPE backup_duration_seconds gauge
backup_duration_seconds $((END - START))
# TYPE backup_last_success_timestamp_seconds gauge
backup_last_success_timestamp_seconds $END
# TYPE backup_size_bytes gauge
backup_size_bytes 52428800
METRICS
echo "Backup xong, da push metric len $PUSHGATEWAY va thoat."
