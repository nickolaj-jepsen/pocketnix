# `nix run .#remote-agent`: nixosModules.remote's services in the foreground, on
# any Linux with Nix, as whoever runs it. The config is in the store: it holds
# no secret, and the same file serves any user, since the agent goes by its own
# user and $XDG_RUNTIME_DIR. Arguments go to the agent.
{
  pkgs,
  self,
}: let
  own = self.packages.${pkgs.stdenv.hostPlatform.system};
  shared = import ./gui-units.nix {
    inherit pkgs;
    inherit (pkgs) lib;
  };
  inherit (shared) remote;
  config = (pkgs.formats.json {}).generate "pocketnix-remote-agent.json" (shared.remoteAgentConfig {});
in
  pkgs.writeShellApplication {
    name = "remote-agent";
    runtimeInputs = [own.pocketnix-remote own.pocketnix-compositor pkgs.coreutils pkgs.util-linux pkgs.wl-clipboard];
    text = ''
      # What keeps the sockets from the machine's other users: Wayland's has no peer check
      # of its own, and the agent hands the GUI stream to whatever holds the GUI's.
      if [[ ''${XDG_RUNTIME_DIR:-} != /* ]]; then
        echo "remote-agent: XDG_RUNTIME_DIR isn't set; a login session sets it" >&2
        exit 1
      fi
      if [[ $(stat -c '%u %a' "$XDG_RUNTIME_DIR" 2>/dev/null) != "$(id -u) 700" ]]; then
        echo "remote-agent: XDG_RUNTIME_DIR ($XDG_RUNTIME_DIR) must be a directory this user owns, mode 0700, as a login session's is" >&2
        exit 1
      fi
      dir=$XDG_RUNTIME_DIR/${remote.dir}
      install -d -m 0700 "$dir"

      # One copy per user. The lock goes with this script however it ends, and a
      # socket a dead run left is the agent's and compositor's to clear.
      exec 9>"$dir/lock"
      if ! flock -n 9; then
        echo "remote-agent: another copy is running for this user" >&2
        exit 1
      fi

      export WAYLAND_DISPLAY=${remote.waylandDisplay}
      export POCKETNIX_GUEST_SOCKET=$XDG_RUNTIME_DIR/${remote.guestSocket}

      # The user's services don't take the lock. The agent would refuse their
      # sockets too, but the rest would have attached to their compositor by then.
      if pocketnix-guest host >/dev/null 2>&1; then
        echo "remote-agent: an agent already serves this user (nixosModules.remote's service?)" >&2
        exit 1
      fi

      pids=()
      stop() {
        trap - EXIT
        kill "''${pids[@]}" 2>/dev/null || true
        wait || true
      }
      trap stop EXIT
      trap 'exit 130' INT
      trap 'exit 143' TERM

      # A script's background jobs start with SIGINT and SIGQUIT ignored, which the
      # agent would pass on to every tab: there Ctrl-C would stop nothing.
      background() {
        env --default-signal=INT,QUIT "$@" 9>&- &
        pids+=($!)
      }
      background pocketnix-agent --config ${config} \
        --listen "unix:$XDG_RUNTIME_DIR/${remote.agentSocket}" \
        --guest-socket "$POCKETNIX_GUEST_SOCKET" --no-power "$@"
      background pocketnix-compositor --wayland-display "$WAYLAND_DISPLAY" --guest-socket "$POCKETNIX_GUEST_SOCKET"
      services=("''${pids[@]}")
      # It ends with wl-paste, as when the compositor isn't up yet; alone, it needn't end the rest.
      (while :; do
        pocketnix-guest clipboard || true
        sleep 1
      done) 9>&- &
      pids+=($!)

      echo "remote-agent: serving unix:$XDG_RUNTIME_DIR/${remote.agentSocket} until interrupted" >&2
      # The first to end ends the others.
      wait -n "''${services[@]}"
    '';
  }
