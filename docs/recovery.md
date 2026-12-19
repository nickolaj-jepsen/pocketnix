# Back up your guest and restore it on a fresh phone

Rebuilding NixOS gets you the system, not your files. This recipe saves your
home directory and, for an [app-managed guest](updates.md#a-managed-guest), your
`/etc/nixos/configuration.nix`. It doesn't copy or replace a VM disk. If the
disk is intact and a new generation won't boot, try the [boot menu](updates.md#a-generation-that-wont-boot) first.
A [checkpoint](updates.md#try-something-then-keep-or-discard-it) isn't a backup:
it's on the same phone and goes with the app's data.

## 1. Save from the guest

Copy [save.sh](../scripts/recovery/save.sh) and [restore.sh](../scripts/recovery/restore.sh)
from a trusted checkout or release into your guest's home (the Android Files
app can do this). Keep a copy with your backup. The scripts use the tools in the
guest; nothing needs to be built. Close programs that are writing files and
allow space on the phone for a compressed copy of your home. In a terminal tab,
**as your guest user**:

```bash
bash ~/save.sh
```

If you **provisioned your own flake**, keep that flake and its secrets on your
computer and use `bash ~/save.sh --home-only` instead.

The result is `~/pocketnix-backup/home.tar.zst` and, for a managed guest, a
plain `configuration.nix` beside it. The script refuses to overwrite an existing
backup. Move the verified older copy **outside your home** before taking another,
so the next archive doesn't include it.

**What's not saved:** caches under `~/.cache`, `~/Android` (even ordinary files
there), mounted filesystems inside the home, and the staging directory itself.
Back up any additional Nix modules, injected secrets, databases or state under
`/var/lib` separately, using the service's own backup procedure. Nix profile
links are not copies of the packages in the store. On a new phone you'll also
need your app setup choices: note your guest user, services and packages.

## 2. Get it off the phone and verify the copy

Copy the whole `pocketnix-backup` folder out using Android Files (the guest's
Files root is its home by default), or from a desktop with [SSH set up](updates.md#pushing-from-a-desktop):

```bash
scp -r phone-usb:pocketnix-backup .
```

**The archive is not encrypted.** It may contain SSH keys and tokens. Use a
trusted, encrypted destination; Downloads on the same phone is not a backup.
Run `sha256sum *` **inside the backup folder** in the guest and again on the
desktop, and compare the names and hashes. If using a cloud provider, check a
downloaded copy. Keep the original guest until you've tried a restore; clearing
app data or uninstalling it deletes its disk.

## 3. Restore into a fresh guest

1. [Set up a new guest](getting-started.md) with the same user. For a managed
   guest, reselect the services and packages in the app; for your own flake,
   provision from that flake. Don't use `--replace` on your working phone to
   practise a restore.
2. Copy your verified backup back to `~/pocketnix-backup` (for example,
   `scp -r pocketnix-backup phone-usb:` from the desktop). Put the trusted
   `restore.sh` in the guest's home. Review `configuration.nix` before applying
   it: this file configures the system as root.
3. List the archive, then choose **one** restore command in the guest. Extraction
   runs as your user, not root, and overwrites matching files in your home:

   ```bash
   tar --zstd -tf ~/pocketnix-backup/home.tar.zst
   bash ~/restore.sh                 # managed guest: whole home and configuration.nix
   bash ~/restore.sh ./.ssh          # managed guest: just .ssh and configuration.nix
   bash ~/restore.sh --home-only     # just the home; don't touch system configuration
   ```

   For a managed restore, the script keeps the first configuration it replaces
   as `/etc/nixos/configuration.nix.before-restore`. Restore any files your
   configuration imports, then tap **Update** in the app. Check a file or open
   an application you care about before discarding the old guest.

The [recovery check](../nix/recovery-test.nix) runs these same scripts on
disposable NixOS guests, transfers the backup over SSH and checks the restored
contents and ownership. Run it on x86_64 Linux with `nix run .#check -- recovery`.
