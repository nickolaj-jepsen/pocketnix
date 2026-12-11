# Runs docs/recovery.md's recipe on two disposable managed guests: one saves its
# state, the next stages it in ~/pocketnix-backup over ssh, as the folder crosses
# between a phone and a desktop, and restores from it selectively. The scripts
# are the guide's, installed here by a copy where the guide says to fetch them
# from the app's release, since a test VM has no internet.
{
  pkgs,
  self,
}: let
  inherit (import (pkgs.path + "/nixos/tests/ssh-keys.nix") pkgs) snakeOilEd25519PrivateKey snakeOilEd25519PublicKey;
  save = ../scripts/recovery/save.sh;
  restore = ../scripts/recovery/restore.sh;
  # What the app's Configure screen sets up: the user, sudo without a password,
  # ssh with the test's key; and no AVF, which a test VM doesn't have.
  guest = {lib, ...}: {
    imports = [self.nixosModules.managed ./managed/configuration.nix];
    # Its options manual would rebuild the node for every option's text; the options-doc check renders them.
    documentation.nixos.enable = false;
    # scp carries the folder from one node to the other.
    environment.systemPackages = [pkgs.openssh];
    pocketnix.guest = {
      avf.enable = false;
      agent.listen = ["tcp:127.0.0.1:9100"];
      managed.selections.user = "alice";
    };
    # Both nodes are the same guest, so one system builds: the test framework
    # otherwise names each node's host after the node.
    networking.hostName = lib.mkForce "pocketnix";
    services.openssh = {
      enable = true;
      settings.PasswordAuthentication = false;
    };
    users.users.alice = {
      isNormalUser = true;
      extraGroups = ["wheel"];
      openssh.authorizedKeys.keys = [snakeOilEd25519PublicKey];
    };
    security.sudo.wheelNeedsPassword = false;
    networking.firewall.allowedTCPPorts = [22];
  };
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-recovery";

    nodes = {
      phone = guest;
      fresh = guest;
    };

    testScript = {nodes, ...}: let
      phoneIp = nodes.phone.networking.primaryIPAddress;
    in ''
      start_all()

      for machine in (phone, fresh):
          # The seed is a oneshot: the agent waits for it, and is still there after.
          machine.wait_for_unit("pocketnix-agent.service")
          machine.wait_for_file("/etc/nixos/configuration.nix")
          machine.succeed("install -D -o alice -m 0755 ${save} /home/alice/save.sh")
          machine.succeed("install -D -o alice -m 0755 ${restore} /home/alice/restore.sh")

      with subtest("a save that fails leaves no half backup"):
          # A file the user can't read stops tar; the folder it began goes with it.
          phone.succeed("install -D -o root -m 0600 /dev/null /home/alice/private")
          phone.fail("runuser -u alice -- bash /home/alice/save.sh")
          phone.fail("runuser -u alice -- test -e /home/alice/pocketnix-backup")
          phone.succeed("rm /home/alice/private")

      with subtest("save.sh stages configuration.nix and the home, and leaves out the cache and Android's folders"):
          phone.succeed("sh -c 'echo \"# kept by the recovery test\" >> /etc/nixos/configuration.nix'")
          phone.succeed("runuser -u alice -- sh -c 'mkdir -p ~/.config/app ~/.ssh ~/.cache ~/Android/shared'")
          phone.succeed("runuser -u alice -- sh -c 'echo setting=1 > ~/.config/app/conf'")
          phone.succeed("runuser -u alice -- sh -c 'echo key > ~/.ssh/id_ed25519'")
          phone.succeed("runuser -u alice -- sh -c 'echo note > ~/notes.txt'")
          phone.succeed("runuser -u alice -- sh -c 'dd if=/dev/zero of=$HOME/.cache/big bs=1M count=8 status=none'")
          phone.succeed("runuser -u alice -- sh -c 'echo android > ~/Android/shared/a'")
          # A shared Android folder mounted in the home is another filesystem.
          phone.succeed("install -d -o alice -g users -m 0755 /home/alice/phone-folder")
          phone.succeed("mount -t tmpfs tmpfs /home/alice/phone-folder")
          phone.succeed("sh -c 'echo mounted > /home/alice/phone-folder/only-on-the-phone'")
          phone.succeed("runuser -u alice -- bash /home/alice/save.sh")

          tar = "/home/alice/pocketnix-backup/home.tar.zst"
          # The home's tar holds .ssh keys, so only its owner may read it.
          assert phone.succeed(f"stat -c %a {tar}").strip() == "600"
          assert phone.succeed("stat -c %a /home/alice/pocketnix-backup").strip() == "700"
          assert phone.succeed(f"stat -c %U {tar}").strip() == "alice"
          members = phone.succeed(f"runuser -u alice -- tar --zstd -tf {tar}").splitlines()
          assert "./.config/app/conf" in members, members
          assert "./.ssh/id_ed25519" in members, members
          assert "./notes.txt" in members, members
          assert not any(m.startswith("./.cache") for m in members), members
          assert not any(m.startswith("./Android") for m in members), members
          assert not any(m.startswith("./pocketnix-backup") for m in members), members
          # --one-file-system: the mount is skipped, its contents with it.
          assert "./phone-folder/only-on-the-phone" not in members, members
          phone.succeed("cmp /home/alice/pocketnix-backup/configuration.nix /etc/nixos/configuration.nix")
          assert phone.succeed("cat /home/alice/pocketnix-backup/configuration.nix").endswith(
              "# kept by the recovery test\n"
          )

      with subtest("a save refuses to overwrite the folder already staged"):
          before = phone.succeed(f"sha256sum {tar}")
          phone.fail("runuser -u alice -- bash /home/alice/save.sh")
          assert phone.succeed(f"sha256sum {tar}") == before

      with subtest("restore.sh refuses to run as root"):
          assert "not root" in phone.fail("HOME=/home/alice bash /home/alice/restore.sh ./.config 2>&1")
          phone.succeed("runuser -u alice -- test -e /home/alice/.config/app/conf")

      with subtest("the folder crosses to the new guest over ssh, and both copies are checked"):
          # The guide's `scp -r phone:pocketnix-backup .`, with its ssh config spelled out.
          sums = phone.succeed("cd /home/alice/pocketnix-backup && sha256sum configuration.nix home.tar.zst")
          # As alice: install -D would make .ssh root's, and a restore as alice can't write there.
          fresh.succeed("runuser -u alice -- install -d -m 700 /home/alice/.ssh")
          fresh.succeed("install -o alice -m 0600 ${snakeOilEd25519PrivateKey} /home/alice/.ssh/id_ed25519")
          phone.wait_for_open_port(22)
          fresh.succeed(
              "runuser -u alice -- scp -q -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null "
              "-i /home/alice/.ssh/id_ed25519 -r alice@${phoneIp}:pocketnix-backup /home/alice/"
          )
          assert fresh.succeed("cd /home/alice/pocketnix-backup && sha256sum configuration.nix home.tar.zst") == sums

      with subtest("restore.sh puts back only the members it is given, and configuration.nix"):
          fresh.succeed("runuser -u alice -- bash /home/alice/restore.sh ./.config")
          assert fresh.succeed("runuser -u alice -- cat /home/alice/.config/app/conf").strip() == "setting=1"
          assert fresh.succeed("stat -c %U /home/alice/.config/app/conf").strip() == "alice"
          # Named members only: the rest of the home stays as the fresh guest had it.
          fresh.fail("test -e /home/alice/notes.txt")
          assert fresh.succeed("cat /home/alice/.ssh/id_ed25519").strip() != "key"
          restored = fresh.succeed("cat /etc/nixos/configuration.nix")
          assert "# kept by the recovery test" in restored, restored
          # 0600: a configuration.nix may hold secrets, and a restore makes no exception.
          assert fresh.succeed("stat -c %a /etc/nixos/configuration.nix").strip() == "600"
          # The configuration.nix it replaced stays beside it.
          before = fresh.succeed("cat /etc/nixos/configuration.nix.before-restore")
          assert "# kept by the recovery test" not in before, before

      with subtest("restore.sh with no members puts the whole home back"):
          fresh.succeed("runuser -u alice -- bash /home/alice/restore.sh")
          assert fresh.succeed("runuser -u alice -- cat /home/alice/notes.txt").strip() == "note"
          assert fresh.succeed("runuser -u alice -- cat /home/alice/.ssh/id_ed25519").strip() == "key"

      with subtest("a flake-provisioned guest can recover its home without a managed config"):
          phone.succeed("mv /home/alice/pocketnix-backup /tmp/managed-backup && rm /etc/nixos/configuration.nix")
          phone.succeed("runuser -u alice -- bash /home/alice/save.sh --home-only")
          phone.fail("test -e /home/alice/pocketnix-backup/configuration.nix")
          phone.succeed("rm /home/alice/notes.txt")
          phone.succeed("runuser -u alice -- bash /home/alice/restore.sh --home-only ./notes.txt")
          assert phone.succeed("cat /home/alice/notes.txt").strip() == "note"
          phone.fail("test -e /etc/nixos/configuration.nix")
    '';
  }
