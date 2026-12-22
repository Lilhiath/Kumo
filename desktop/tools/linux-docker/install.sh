#!/bin/bash
# Clean Ubuntu: install the .deb like a user would, start Kumo on a virtual display for 40 s,
# check the data folder permissions, then uninstall.
set -uo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
deb=$(ls /pkg/kumo_*_amd64.deb | head -n 1)
apt-get install -y -qq "$deb" > /tmp/apt.txt 2>&1; echo "apt install exit $? ($deb)"
grep -E "kumo|xdg|rror" /tmp/apt.txt | grep -v -E "^(Selecting|Preparing|Unpacking)" | tail -n 5
dpkg -s kumo | grep -E "^(Status|Version|Depends)"
apt-get install -y -qq --no-install-recommends xvfb xauth > /dev/null 2>&1
useradd -m tester
( sleep 30; echo "--- bundled tor running after 30 s ---"; ps -eo user,args | grep -c '^tester  */opt/kumo/lib/app/resources/tor ' ) &
su tester -c "cd ~ && timeout 40 xvfb-run -a /opt/kumo/bin/Kumo > /tmp/kumo-out.txt 2>&1; echo \"kumo exit \$? (124 = still running after 40 s)\""
wait
echo "--- app output (tail) ---"
tail -n 6 /tmp/kumo-out.txt
echo "--- data folder ---"
stat -c '%A %U %n' /home/tester/.local/share/kumo
apt-get remove -y -qq kumo > /tmp/rm.txt 2>&1; echo "apt remove exit $?"
dpkg -s kumo 2>&1 | grep -E "^Status|not installed"
ls /opt/kumo 2>&1 | head -2
