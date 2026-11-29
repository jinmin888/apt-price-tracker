#!/bin/sh
# 헤드풀 Chromium이 쓸 가상 화면(Xvfb)을 띄운 뒤 앱을 실행한다.
# (xvfb-run은 PID 1에서 Xvfb 준비 신호를 못 받아 멈추므로 직접 띄운다)
rm -f /tmp/.X99-lock
Xvfb :99 -screen 0 1280x900x24 -nolisten tcp >/dev/null 2>&1 &
export DISPLAY=:99
for i in $(seq 1 50); do [ -e /tmp/.X11-unix/X99 ] && break; sleep 0.1; done
exec java -jar /app/app.jar "$@"
