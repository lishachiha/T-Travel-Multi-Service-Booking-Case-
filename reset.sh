#!/bin/bash
# Сброс базы и режимов моков между прогонами демо.
# Запуск: bash reset.sh (из корня репозитория, пока работает docker compose up)
cd "$(dirname "$0")"
docker compose exec -T db psql -U trips -d trips -c "TRUNCATE order_events, order_steps, orders CASCADE;"
curl -s -X POST localhost:8081/mock/admin/reset > /dev/null && echo "Моки сброшены: режимы ok, брони очищены"
echo "Готово"
