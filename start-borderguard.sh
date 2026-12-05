#!/bin/bash
if pgrep -f "dashboard-1.0.0.jar" > /dev/null; then
    xdg-open http://localhost:8080 >/dev/null 2>&1 &
    exit 0
fi

cd /home/viswesh/borderguard-ai
nohup java -jar target/dashboard-1.0.0.jar > borderguard.log 2>&1 &
for i in {1..20}; do
    if ss -tln | grep -q ":8080 "; then
        xdg-open http://localhost:8080 >/dev/null 2>&1 &
        exit 0
    fi
    sleep 0.5
done
