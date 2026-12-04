#!/bin/bash
cd ~/borderguard-ai || exit 1
(sleep 4 && xdg-open http://localhost:8080 >/dev/null 2>&1) &
mvn spring-boot:run
exec bash
