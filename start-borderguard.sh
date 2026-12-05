#!/bin/bash
if curl -s http://localhost:8080 > /dev/null; then
    xdg-open http://localhost:8080 &
    exit 0
fi

pkill -f dashboard-1.0.0.jar 2>/dev/null || true
fuser -k 8080/tcp 2>/dev/null || true
sleep 1
cd /home/viswesh/borderguard-ai
nohup java -jar target/dashboard-1.0.0.jar > borderguard.log 2>&1 &
for i in {1..15}; do
    if curl -s http://localhost:8080 > /dev/null; then
        xdg-open http://localhost:8080 &
        break
    fi
    sleep 0.5
done
