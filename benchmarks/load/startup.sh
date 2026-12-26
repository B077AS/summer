#!/bin/bash
# startup.sh <server>: milliseconds from starting the process to its first answer, and its memory then
from=$(date +%s%N)
/start.sh "$1" > /tmp/log 2>&1 &
until exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET / HTTP/1.1\r\nHost: localhost\r\n\r\n' >&3 && read -r -t 5 line <&3 && [[ $line == *200* ]]; do
    exec 3>&-
    sleep 0.002
done 2> /dev/null
to=$(date +%s%N)
sleep 1
echo "$(((to - from) / 1000000)) $(awk '/VmRSS/ { print int($2 / 1024) }' /proc/$!/status)"
kill $!
