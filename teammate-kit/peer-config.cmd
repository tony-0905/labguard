@echo off
rem Change this address if the broker computer gets a new hotspot IP.
rem 2026-12-07: broker 是本机 VMware 虚拟机里的 EMQX，主机用 netsh portproxy
rem 把 0.0.0.0:1883 转发到 192.168.100.101:1883，热点网段入口即 192.168.137.1:1883。
set "LABGUARD_MQTT_HOST=192.168.137.1"
set "LABGUARD_MQTT_PORT=1883"
