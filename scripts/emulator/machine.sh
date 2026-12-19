#!/usr/bin/env bash
# The "machine" the emulator reaches at 10.0.2.2: throwaway sshds on high loopback ports as
# this user, with their own keys and authorized_keys, and remote-agent on a runtime directory of
# its own. Nothing touches ~/.ssh. usage: machine.sh start|sshd|stop|rekey; sshd is start without the agent
set -uo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck disable=SC1091
. "$(dirname "$0")/state.sh"
D=$STATE/machine
gradle_bin=$(nix eval --raw "$repo#apps.x86_64-linux.gradle.program" 2>/dev/null)
sshd=$(grep -o "POCKETNIX_SSHD=[^ ]*" "$gradle_bin" | head -1 | cut -d= -f2 | tr -d "'\"")
keygen=$(dirname "$sshd")/ssh-keygen
user=$(id -un)
conf() {
  cat <<CFG
ListenAddress 127.0.0.1
Port $1
HostKey $D/host$1
PidFile $D/sshd$1.pid
UsePAM no
StrictModes no
AuthorizedKeysFile $D/authorized_keys
AuthenticationMethods publickey
PasswordAuthentication no
KbdInteractiveAuthentication no
AllowUsers $user
AllowStreamLocalForwarding yes
AllowTcpForwarding local
X11Forwarding no
SetEnv XDG_RUNTIME_DIR=$D/run
LogLevel DEBUG1
CFG
}
startd() {
  conf "$1" >"$D/sshd$1.conf"
  "$sshd" -D -e -f "$D/sshd$1.conf" >>"$D/sshd$1.log" 2>&1 &
  echo $! >"$D/sshd$1.bgpid"
}
stopd() {
  [ -f "$D/sshd$1.bgpid" ] && kill "$(cat "$D/sshd$1.bgpid")" 2>/dev/null
  rm -f "${D:?}/sshd$1.bgpid"
}
case $1 in
start | sshd)
  mkdir -p "$D/run"
  chmod 700 "$D/run"
  rm -f "${D:?}"/*.log "${D:?}"/fp*
  : >"$D/authorized_keys"
  for p in 2298 2299; do
    rm -f "${D:?}/host$p" "${D:?}/host$p.pub"
    "$keygen" -q -t ed25519 -N '' -f "$D/host$p"
    startd $p
  done
  for p in 2298 2299; do "$keygen" -l -f "$D/host$p" | cut -d' ' -f2 >"$D/fp$p"; done
  [ "$1" = sshd ] && exit
  XDG_RUNTIME_DIR=$D/run nix run "$repo#remote-agent" >"$D/agent.log" 2>&1 &
  echo $! >"$D/agent.bgpid"
  for _ in $(seq 120); do [ -S "$D/run/pocketnix/agent.sock" ] && break; sleep 1; done
  [ -S "$D/run/pocketnix/agent.sock" ] || { echo "no agent: $D/agent.log" >&2; exit 1; }
  ;;
rekey)
  stopd 2298
  sleep 1
  rm -f "${D:?}/host2298" "${D:?}/host2298.pub"
  "$keygen" -q -t ed25519 -N '' -f "$D/host2298"
  "$keygen" -l -f "$D/host2298" | cut -d' ' -f2 >"$D/fp2298.new"
  startd 2298
  sleep 1
  ;;
stop)
  stopd 2298
  stopd 2299
  # `nix run` execs the script, whose trap stops what it started.
  [ -f "$D/agent.bgpid" ] && kill "$(cat "$D/agent.bgpid")" 2>/dev/null
  rm -f "${D:?}/agent.bgpid" "${D:?}/authorized_keys" "${D:?}"/host*
  ;;
esac
