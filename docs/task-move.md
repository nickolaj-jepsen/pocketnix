# Move a task to another machine (experimental)

Start work with Claude Code on the desktop, go on with it in the phone's guest, and take
it home again. [`scripts/task-move.sh`](../scripts/task-move.sh) carries one git worktree,
with its staged, unstaged and untracked changes, and one Claude Code conversation to the
same path on another machine over ssh, and prints the command that resumes it there.

It never deletes or changes the copy it takes from, and refuses to replace work that only
the other machine has. It is experimental: the [check](../nix/task-move-test.nix) moves
real worktrees between two machines, but has no Claude Code, whose files aren't a
documented format. That a conversation goes on well after a move isn't proven.

## Set up once

- **ssh to the guest** from the machine you run the script on: [Reach it from your
  desktop](getting-started.md#5-reach-it-from-your-desktop). Ports, keys and proxies go
  in `~/.ssh/config`, so that `ssh phone` works by itself. Only one of the two machines
  has to reach the other. Use the network rather than `adb forward` for a large move,
  as bulk transfers over USB can drop the device.
- **git** on both. A managed guest takes it from the app's packages, or from
  `environment.systemPackages = [pkgs.git];` in its `/etc/nixos/configuration.nix`.
- **Claude Code**, signed in, on both, and no older on the machine you move to.
- **The same user name and home** on both. The worktree lands at the same absolute path,
  and the conversation names files by it.
- **The same git settings** for what is ignored, line endings and filters (`git-lfs`, say).
  Where they differ the script says which files came out differently, and puts back what
  the other machine had.

## Move it there and back

Exit Claude Code in the worktree first. Then, on the desktop:

```bash
cd ~/dev/app
bash ~/dev/pocketnix/scripts/task-move.sh to phone
```

It shows what will go, asks about the files git ignores, and ends with the command to
continue with on the phone. To bring the task back, run this on the desktop:

```bash
bash ~/dev/pocketnix/scripts/task-move.sh from phone ~/dev/app
```

Run without arguments, the script lists its options. Claude asks whether you trust the
directory the first time it runs there.

If the worktree is a linked one (`git worktree add`) and its main repository is at the
same path on the other machine, it becomes a linked worktree there too. So clone the main
repository there first if you move several. Otherwise it becomes a clone of its own.

Work in one place at a time. The copy you left stays as it was, and is replaced when the
task comes back, but if both have gone on, the script refuses.

> [!WARNING]
> A conversation holds whatever Claude read in it, secrets included, and the move copies
> it. Only move to a machine you'd trust with that.

## Ignored files

Files git ignores, such as `.env` or `node_modules`, don't move by themselves. The script
lists them, and you pick by number, or with `--with .env` when there is no terminal to ask
on. One that is already on the other machine is kept, never overwritten, and the script
says so if it differs. If a link on the other machine is in the way, the script keeps the
link and skips the files behind it. One that only this machine ignores, by `.git/info/exclude` or your
own git configuration, is an untracked file on the other: the script says so, and you add it
to the ignored files there before it is committed or moved on.

## What isn't carried

- Ignored files you didn't pick, empty directories, and file modes other than executable.
- Other branches, stashes, tags, hooks, the repository's git configuration, upstream
  settings, and `git-lfs` objects.
- Claude's memory, settings, login, task list and rewind checkpoints. Commands the
  conversation had running have stopped.

## When it refuses

A refusal starts with `refused:` and a word for the reason, says what to do, and has
changed nothing on the machine you move to. There is no option to force it. The two that
need a decision from you:

- **`diverged`**: the other machine has changes or commits this one never had. Look at
  `git status` and `git log` on both, and commit, stash or remove what one of them has.
- **`diverged-conversation`**: the conversation went on in both places. Opening the old
  copy on the desktop is enough for that. Rename the `.jsonl` file you don't want to keep;
  the directory beside it is then set aside by the script.

`running` goes by files Claude Code keeps about its open sessions, which a new version may
change. So exit it yourself, and don't count on the script to notice.

## Get a replaced state back

When a move replaces uncommitted changes, they are kept as a commit in the shape of a
stash, `refs/worktree/pocketnix/before`, until the next move to that worktree. To look at
them, in that worktree:

```bash
before=$(git rev-parse refs/worktree/pocketnix/before)
git worktree add --detach ../app-before "$before^1"
cd ../app-before
git stash apply --index "$before"
```

Do the same when a move says that the worktree may be half updated, which happens if files
can't be written (a full disk, a read-only directory). The copy it came from is whole.
