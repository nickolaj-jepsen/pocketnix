# scripts/task-move.sh between two NixOS machines that know nothing of pocketnix, over real
# ssh: a task goes from `desktop` to `phone`, whose login shell isn't bash, and back, and
# every refusal leaves the target as it was. Claude Code isn't here: its files are literal
# ones, so that it resumes a moved conversation is for a person to check (docs/task-move.md).
{pkgs}: let
  inherit (pkgs) lib;
  inherit (import (pkgs.path + "/nixos/tests/ssh-keys.nix") pkgs) snakeOilEd25519PrivateKey snakeOilEd25519PublicKey;

  # Everything a refusal must leave alone, for a worktree that may not be there.
  snapshot = pkgs.writeShellScript "snapshot" ''
    set -eu
    find ~/.claude -type f 2>/dev/null | sort | xargs -rd '\n' sha256sum
    cd "$1" 2>/dev/null || { echo absent; exit 0; }
    find . -path ./.git -prune -o -printf '%P %y %m %l\n' | sort
    find . -path ./.git -prune -o -type f -print | sort | xargs -rd '\n' sha256sum
    git=$(git rev-parse --absolute-git-dir 2>/dev/null) || exit 0
    sha256sum "$git/HEAD" "$git/index"
    git for-each-ref
  '';
  # The source, whole: all of its repository but the one file a move adds to.
  everything = pkgs.writeShellScript "everything" ''
    set -eu
    cd "$1"
    find . -type f ! -name pocketnix-task-move | sort | xargs -rd '\n' sha256sum
    find . -printf '%P %y %m %l\n' | grep -v pocketnix-task-move | sort
  '';
  # An ssh that loses the connection half way through a payload, which only `unpack` is sent.
  cutSsh = pkgs.writeShellScriptBin "ssh" ''
    cat > /tmp/sent
    size=$(stat -c %s /tmp/sent)
    if grep -aq '^unpack ' /tmp/sent; then size=$((size - 20000)); fi
    head -c "$size" /tmp/sent | ${pkgs.openssh}/bin/ssh "$@"
  '';
  # An ssh that has the other machine's $RACE written to between the check and the move.
  raceSsh = pkgs.writeShellScriptBin "ssh" ''
    cat > /tmp/sent
    if grep -aq '^unpack ' /tmp/sent; then echo "echo late > '$RACE'" | ${pkgs.openssh}/bin/ssh "$@"; fi
    ${pkgs.openssh}/bin/ssh "$@" < /tmp/sent
  '';
  # An ssh to a machine that says the conversation is one directory up.
  lyingSsh = pkgs.writeShellScriptBin "ssh" ''
    sed 's/"$files" "$project" "$session"/"$files" .. skills/' | ${pkgs.openssh}/bin/ssh "$@"
  '';

  machine = {nodes, ...}: {
    documentation.nixos.enable = false;
    environment.systemPackages = [pkgs.git];
    programs.fish.enable = true;
    programs.ssh.extraConfig = ''
      Host desktop
        HostName ${nodes.desktop.networking.primaryIPAddress}
      Host phone
        HostName ${nodes.phone.networking.primaryIPAddress}
      Host *
        StrictHostKeyChecking no
        UserKnownHostsFile /dev/null
        LogLevel ERROR
    '';
    services.openssh = {
      enable = true;
      settings.PasswordAuthentication = false;
    };
    users.users.alice = {
      isNormalUser = true;
      openssh.authorizedKeys.keys = [snakeOilEd25519PublicKey];
    };
  };
in
  pkgs.testers.runNixOSTest {
    name = "pocketnix-task-move";

    nodes = {
      desktop = machine;
      phone = {
        imports = [machine];
        users.users.alice.shell = pkgs.fish;
      };
    };

    testScript = ''
      import shlex

      SCRIPT = "${../scripts/task-move.sh}"
      DEV = "/home/alice/dev"


      def alice(script):
          return "runuser -u alice -- env HOME=/home/alice USER=alice SHELL=${pkgs.bash}/bin/bash ${pkgs.bash}/bin/bash -euc " + shlex.quote(script)


      def run(machine, script):
          return machine.succeed(alice(script))


      def move(machine, args, path="$PATH"):
          """The script as a user without a terminal runs it: its exit status and all it prints."""
          return machine.execute(alice(f"PATH={path}; bash {SCRIPT} {args} </dev/null 2>&1"))


      def moved(machine, args):
          status, out = move(machine, args)
          assert status == 0, out
          return out


      def refused(token, machine, args, target, dir, path="$PATH"):
          """`args` is refused with `token`, and `target` is as it was."""
          before = run(target, f"${snapshot} {dir}")
          status, out = move(machine, args, path)
          assert status == 1 and f"refused: {token}: " in out, out
          after = run(target, f"${snapshot} {dir}")
          assert after == before, f"{before}\nbecame\n{after}"


      def transcript(dir, id):
          return f"/home/alice/.claude/projects/{dir.replace('/', '-')}/{id}.jsonl"


      tasks = 0


      def task(name):
          """A repository on the desktop with a commit, uncommitted changes and a conversation."""
          global tasks
          tasks += 1
          dir = f"{DEV}/{name}"
          id = f"{tasks:08d}-c59b-4a48-a5fd-45d437c18c78"
          run(desktop, f"""
              git init -q {dir}
              cd {dir}
              printf '.env\\nnode_modules/\\n' > .gitignore
              echo one > file
              echo gone > gone
              git add .
              git commit -qm first
              echo two > file
              echo new > new
              mkdir -p $(dirname {transcript(dir, id)})
              printf '%s\\n' '{{"type":"user"}}' '{{"type":"assistant"}}' > {transcript(dir, id)}
          """)
          return dir, id


      start_all()
      for machine in (desktop, phone):
          machine.wait_for_unit("sshd.service")
          machine.wait_for_open_port(22)
          run(machine, """
              install -d -m 700 ~/.ssh
              install -m 600 ${snakeOilEd25519PrivateKey} ~/.ssh/id_ed25519
              git config --global user.name Alice
              git config --global user.email alice@example.org
              git config --global init.defaultBranch main
          """)

      with subtest("the script passes shellcheck"):
          desktop.succeed(f"${pkgs.shellcheck}/bin/shellcheck {SCRIPT}")

      APP = f"{DEV}/app"
      ID = "1495f425-c59b-4a48-a5fd-45d437c18c78"
      run(desktop, f"""
          git init -q {APP}
          cd {APP}
          git remote add origin https://alice:hunter2@example.org/app.git
          printf '.env\\nnode_modules/\\n' > .gitignore
          echo one > both
          echo gone > gone
          echo kept > uncached
          echo tool > tool
          echo file > becomes-dir
          mkdir becomes-file
          echo x > becomes-file/x
          git add .
          git commit -qm first
          git switch -qc topic
          echo more > more
          git add more
          git commit -qm second
          echo staged > both
          git add both
          echo working > both
          rm gone
          git rm -q --cached uncached
          chmod +x tool
          ln -s both link
          rm becomes-dir
          mkdir becomes-dir
          echo y > becomes-dir/y
          rm -r becomes-file
          echo z > becomes-file
          printf 'caf\\303\\251' > "$(printf 'a caf\\303\\251')"
          echo quote > "it's \\"quoted\\""
          printf '\\000\\377\\001' > binary
          echo SECRET=1 > .env
          chmod 600 .env
          mkdir node_modules
          echo dep > node_modules/dep
          projects=~/.claude/projects/-home-alice-dev-app
          mkdir -p $projects/{ID}/subagents
          echo '{{"type":"user"}}' > $projects/{ID}.jsonl
          echo '{{"type":"subagent"}}' > $projects/{ID}/subagents/agent-1.jsonl
          chmod -R go+r ~/.claude
          echo '{{"type":"old"}}' > $projects/00000000-c59b-4a48-a5fd-45d437c18c78.jsonl
          touch -d '2020-01-01' $projects/00000000-c59b-4a48-a5fd-45d437c18c78.jsonl
      """)
      whole = run(desktop, f"${everything} {APP}")
      out = moved(desktop, f"to phone {APP}")

      with subtest("a dirty worktree arrives whole"):
          status = f"git -C {APP} status --porcelain -z"
          assert run(phone, status) == run(desktop, status) != ""
          assert run(phone, f"cd {APP} && git show :both && cat both") == "staged\nworking\n"
          assert run(phone, f"cd {APP} && git symbolic-ref HEAD && git rev-parse HEAD") == run(
              desktop, f"cd {APP} && echo refs/heads/topic && git rev-parse HEAD"
          )
          run(phone, f"""
              cd {APP}
              test ! -e gone
              test "$(readlink link)" = both
              test -x tool
              test "$(cat becomes-dir/y becomes-file uncached)" = "$(printf 'y\\nz\\nkept')"
              test "$(cat "$(printf 'a caf\\303\\251')")" = "$(printf 'caf\\303\\251')"
              test "$(cat "it's \\"quoted\\"")" = quote
              printf '\\000\\377\\001' | cmp - binary
              git fsck --strict
          """)

      with subtest("the source is untouched"):
          assert run(desktop, f"${everything} {APP}") == whole

      with subtest("a password in the remote's address stays behind"):
          assert run(phone, f"git -C {APP} remote") == ""

      with subtest("the conversation arrives at the same project directory, readable only by its user"):
          there = run(phone, "cd ~/.claude/projects && find . -type f -printf '%P %m\\n' | sort")
          assert there.splitlines() == [
              f"-home-alice-dev-app/{ID}.jsonl 600",
              f"-home-alice-dev-app/{ID}/subagents/agent-1.jsonl 600",
          ], there
          assert run(phone, "stat -c %a ~/.claude/projects ~/.claude/projects/-home-alice-dev-app").split() == ["700", "700"]
          run(phone, f"grep -q user {transcript(APP, ID)}")
          assert f"cd '{APP}' && claude --resume {ID}" in out, out

      with subtest("ignored files are listed and left behind"):
          assert ".env" in out and "node_modules/" in out, out
          run(phone, f"cd {APP} && test ! -e .env && test ! -e node_modules")

      with subtest("the same move twice changes nothing"):
          before = run(phone, f"${snapshot} {APP}")
          assert "the same already" in moved(desktop, f"to phone {APP}")
          assert run(phone, f"${snapshot} {APP}") == before

      with subtest("an ignored file asked for is copied"):
          assert move(desktop, f"to phone --with file-that-is-not-there {APP}")[0] == 2
          assert move(desktop, f"to phone --with both {APP}")[0] == 2
          moved(desktop, f"to phone --with node_modules {APP}")
          run(phone, f"cd {APP} && grep -q dep node_modules/dep && test ! -e .env")
          # With a terminal it asks: 1 is .env.
          run(desktop, f"echo 1 | script -qec 'bash {SCRIPT} to phone {APP}' /dev/null >&2")
          run(phone, f"cd {APP} && grep -q SECRET=1 .env && test $(stat -c %a .env) = 600")

      with subtest("an existing ignored file is kept"):
          run(phone, f"echo SECRET=phone > {APP}/.env")
          out = moved(desktop, f"to phone --with .env {APP}")
          assert "kept phone's .env, which differs" in out, out
          run(phone, f"grep -q SECRET=phone {APP}/.env")

      with subtest("the task comes back over the desktop's old uncommitted files"):
          run(phone, f"""
              cd {APP}
              git add -A
              git commit -qm third
              echo later > both
              rm becomes-file
              echo '{{"type":"assistant"}}' >> {transcript(APP, ID)}
          """)
          there = run(phone, f"${everything} {APP}")
          out = moved(desktop, f"from phone {APP}")
          assert "Continue here with" in out, out
          assert run(phone, f"${everything} {APP}") == there
          run(desktop, f"""
              cd {APP}
              test "$(git log -1 --format=%s topic)" = third
              test "$(cat both)" = later
              test ! -e becomes-file
              grep -q assistant {transcript(APP, ID)}
              grep -q SECRET=1 .env
          """)
          # docs/task-move.md's way to what was replaced.
          run(desktop, f"""
              cd {APP}
              before=$(git rev-parse refs/worktree/pocketnix/before)
              git worktree add -q --detach ../app-before "$before^1"
              cd ../app-before
              git stash apply -q --index "$before"
              test "$(git show :both; cat both)" = "$(printf 'staged\\nworking')"
              test ! -e gone
              test -e becomes-file
          """)

      with subtest("bringing it back from the phone's side works too"):
          run(phone, f"cd {APP} && git add -A && git commit -qm fourth && echo phone > both")
          moved(phone, f"to desktop {APP}")
          assert run(desktop, f"cd {APP} && git log -1 --format=%s && cat both") == "fourth\nphone\n"
          # And from a machine that held the task, as it was when it last did.
          moved(phone, f"from desktop {APP}")

      with subtest("only the conversation grew"):
          run(desktop, f"echo '{{\"type\":\"user\"}}' >> {transcript(APP, ID)}")
          before = run(phone, f"git -C {APP} rev-parse refs/worktree/pocketnix/before || true")
          moved(desktop, f"to phone {APP}")
          assert run(phone, f"wc -l < {transcript(APP, ID)}") == "3\n"
          assert run(phone, f"git -C {APP} rev-parse refs/worktree/pocketnix/before || true") == before

      with subtest("it lands as a linked worktree where the repository is there"):
          dir, id = task("linked")
          moved(desktop, f"to phone --no-session {dir}")
          run(phone, f"test -d {dir}/.git")
          run(desktop, f"git -C {dir} worktree add -q -b side {DEV}/linked-side && echo side > {DEV}/linked-side/side")
          out = moved(desktop, f"to phone --no-session {DEV}/linked-side")
          assert f"a worktree of {dir}/.git" in out, out
          assert "claude" not in out, out
          assert run(phone, f"cd {DEV}/linked-side && git rev-parse --git-common-dir && git symbolic-ref HEAD && cat side") == (
              f"{dir}/.git\nrefs/heads/side\nside\n"
          )
          run(phone, f"echo phone > {DEV}/linked-side/side")
          moved(desktop, f"from phone --no-session {DEV}/linked-side")
          run(desktop, f"grep -q phone {DEV}/linked-side/side")

      with subtest("a linked worktree whose directory is gone stays registered"):
          run(phone, f"rm -r {DEV}/linked-side")
          before = run(phone, f"git -C {dir} worktree list --porcelain")
          status, out = move(desktop, f"to phone --no-session {DEV}/linked-side")
          assert status == 1 and "Nothing was changed" in out, out
          assert run(phone, f"git -C {dir} worktree list --porcelain") == before
          run(phone, f"git -C {dir} worktree prune && test ! -e {DEV}/linked-side")
          moved(desktop, f"to phone --no-session {DEV}/linked-side")

      with subtest("and as a separate clone where it isn't"):
          dir, id = task("lone")
          run(desktop, f"git -C {dir} remote add origin git@example.org:lone.git")
          run(desktop, f"git -C {dir} worktree add -q --detach {DEV}/lone-side")
          out = moved(desktop, f"to phone --no-session {DEV}/lone-side")
          assert "a separate clone" in out, out
          run(phone, f"""
              cd {DEV}/lone-side
              test -d .git
              ! git symbolic-ref -q HEAD
              test "$(git config remote.origin.url)" = git@example.org:lone.git
          """)

      with subtest("diverged: what the target alone has is never replaced"):
          # (the name, what happens on the phone after the move)
          changes = {
              "edit": "echo phone > file",
              "staged": "git add file",
              "untracked": "echo phone > phone",
              "commit": "git commit -qam phone",
              "branch": "git switch -qc other",
          }
          for name, change in changes.items():
              dir, id = task(f"diverged-{name}")
              moved(desktop, f"to phone {dir}")
              run(phone, f"cd {dir} && {change}")
              refused("diverged", desktop, f"to phone {dir}", phone, dir)
              # The desktop's own later work, on the way back.
              run(desktop, f"echo desktop > {dir}/desktop")
              refused("diverged", desktop, f"from phone {dir}", desktop, dir)

      with subtest("diverged and branch-in-use: the target's branch of that name"):
          dir, id = task("branches")
          moved(desktop, f"to phone --no-session {dir}")
          run(desktop, f"git -C {dir} worktree add -q -b side {dir}-side")
          # Another worktree has it, then none has but it went on by itself, then it is behind.
          run(phone, f"git -C {dir} worktree add -q -b side {dir}-other && git -C {dir}-other commit -q --allow-empty -m phone")
          refused("branch-in-use", desktop, f"to phone --no-session {dir}-side", phone, f"{dir}-side")
          run(phone, f"git -C {dir} worktree remove {dir}-other")
          refused("diverged", desktop, f"to phone --no-session {dir}-side", phone, f"{dir}-side")
          run(phone, f"git -C {dir} branch -f side side^")
          run(desktop, f"git -C {dir}-side commit -q --allow-empty -m desktop")
          moved(desktop, f"to phone --no-session {dir}-side")
          assert run(phone, f"git -C {dir}-side log -1 --format=%s side") == "desktop\n"

      with subtest("a clean clone that is behind is replaced"):
          dir, id = task("behind")
          moved(desktop, f"to phone {dir}")
          run(phone, f"cd {dir} && git reset -q --hard && git clean -qfd && rm .git/pocketnix-task-move")
          run(desktop, f"cd {dir} && rm .git/pocketnix-task-move && git commit -qam second && echo three > file")
          moved(desktop, f"to phone {dir}")
          run(phone, f"cd {dir} && test \"$(git log -1 --format=%s)\" = second && grep -q three file")

      with subtest("diverged-conversation"):
          dir, id = task("conversation")
          moved(desktop, f"to phone {dir}")
          run(phone, f"echo phone >> {transcript(dir, id)}")
          run(desktop, f"echo desktop >> {transcript(dir, id)}")
          refused("diverged-conversation", desktop, f"to phone {dir}", phone, dir)
          run(phone, f"rm {transcript(dir, id)} && mkdir ~/.claude/projects/elsewhere && echo > ~/.claude/projects/elsewhere/{id}.jsonl")
          refused("diverged-conversation", desktop, f"to phone {dir}", phone, dir)

      with subtest("no-conversation"):
          dir, id = task("silent")
          run(desktop, f"rm {transcript(dir, id)}")
          refused("no-conversation", desktop, f"to phone {dir}", phone, dir)
          refused("no-conversation", desktop, f"to phone --session {id} {dir}", phone, dir)
          # Named, it may be another directory's, and lands under that one's name.
          moved(desktop, f"to phone --session {ID} {dir}")

      with subtest("blocked: an ignored file in the way is named, not overwritten"):
          dir, id = task("blocked")
          moved(desktop, f"to phone {dir}")
          run(phone, f"cd {dir} && echo secret > .env && echo dep > node_modules")
          run(phone, f"cd {dir} && printf 'node_modules\\n' >> .git/info/exclude")
          run(desktop, f"cd {dir} && echo public > .env && mkdir node_modules && echo dep > node_modules/dep && git add -f .env node_modules")
          refused("blocked", desktop, f"to phone {dir}", phone, dir)
          out = move(desktop, f"to phone {dir}")[1]
          assert ".env" in out and "node_modules" in out, out
          # A directory with ignored files in it where a file must go.
          dir, id = task("blocked-dir")
          run(desktop, f"cd {dir} && mkdir sub && echo a > sub/a && git add sub && git commit -qm sub")
          moved(desktop, f"to phone {dir}")
          run(phone, f"echo secret > {dir}/sub/.env")
          run(desktop, f"cd {dir} && rm -r sub && echo file > sub")
          refused("blocked", desktop, f"to phone {dir}", phone, dir)

      with subtest("occupied"):
          dir, id = task("occupied")
          run(phone, f"mkdir -p {dir} && echo mine > {dir}/mine")
          refused("occupied", desktop, f"to phone {dir}", phone, dir)
          run(phone, f"rm {dir}/mine")
          moved(desktop, f"to phone {dir}")

      with subtest("unfinished"):
          dir, id = task("unfinished")
          run(desktop, f"cd {dir} && git switch -qc side && git commit -qam side && git switch -q main && echo main > file && git commit -qam main")
          run(desktop, f"cd {dir} && ! git merge -q side")
          refused("unfinished", desktop, f"to phone {dir}", phone, dir)
          # And on the target.
          run(desktop, f"cd {dir} && git merge --abort")
          moved(desktop, f"to phone {dir}")
          run(phone, f"cd {dir} && git switch -qc side main^ && echo side > file && git commit -qam side && ! git merge -q main")
          refused("unfinished", desktop, f"to phone {dir}", phone, dir)

      with subtest("unsupported: a repository inside"):
          dir, id = task("nested")
          run(desktop, f"cd {dir} && git init -q inner")
          refused("unsupported", desktop, f"to phone {dir}", phone, dir)
          run(desktop, f"cd {dir}/inner && git commit -q --allow-empty -m inner")
          refused("unsupported", desktop, f"to phone {dir}", phone, dir)

      with subtest("running: a live Claude on either side, but not a dead one"):
          dir, id = task("running")
          moved(desktop, f"to phone {dir}")
          for machine in (desktop, phone):
              pid = run(machine, "sleep 1000 >/dev/null 2>&1 & echo $!").strip()
              start = run(machine, f"cut -d' ' -f22 /proc/{pid}/stat").strip()
              sessions = "/home/alice/.claude/sessions"
              for who in (f'"sessionId":"{id}","cwd":"/"', f'"sessionId":"x","cwd":"{dir}/sub"'):
                  live = f'{{"pid":{pid},{who},"procStart":"{start}"}}'
                  run(machine, f"mkdir -p {sessions} && echo {shlex.quote(live)} > {sessions}/{pid}.json")
                  refused("running", desktop, f"to phone {dir}", phone, dir)
              # The pid is another process's by now, and then nobody's.
              reused = f'{{"pid":{pid},"sessionId":"{id}","cwd":"{dir}","procStart":"1"}}'
              run(machine, f"echo {shlex.quote(reused)} > {sessions}/{pid}.json")
              moved(desktop, f"to phone {dir}")
              dead = f'{{"pid":{pid},"sessionId":"{id}","cwd":"{dir}"}}'
              run(machine, f"echo {shlex.quote(dead)} > {sessions}/{pid}.json; kill {pid}")
              machine.wait_until_fails(f"test -e /proc/{pid}")
              moved(desktop, f"to phone {dir}")
              run(machine, f"rm -r {sessions}")

      with subtest("missing-tool"):
          dir, id = task("no-git")
          # All that a side needs, and then without git.
          needs = "${lib.makeBinPath [pkgs.bash pkgs.coreutils pkgs.gnutar pkgs.openssh]}"
          refused("missing-tool", desktop, f"to phone {dir}", phone, dir, needs)
          status, out = move(desktop, f"to phone {dir}", needs + ":${pkgs.git}/bin")
          assert status == 0, out

      with subtest("a cut connection touches nothing"):
          dir, id = task("cut")
          run(desktop, f"head -c 100000 /dev/urandom > {dir}/large")
          before = run(phone, f"${snapshot} {dir}")
          status, out = move(desktop, f"to phone {dir}", "${cutSsh}/bin:$PATH")
          assert status == 1 and "Nothing was changed" in out, out
          assert run(phone, f"${snapshot} {dir}") == before
          moved(desktop, f"to phone {dir}")

      with subtest("changed: the target, between the check and the move"):
          dir, id = task("race")
          moved(desktop, f"to phone {dir}")
          run(desktop, f"echo three > {dir}/file")
          path = f"${raceSsh}/bin:$PATH; export RACE={dir}/late"
          status, out = move(desktop, f"to phone {dir}", path)
          assert status == 1 and "refused: changed: " in out, out
          assert run(phone, f"cd {dir} && cat file late") == "two\nlate\n"

      with subtest("a worktree that git sees otherwise after the move is put back"):
          # (the name, what the phone has meanwhile: another branch, no branch, changes)
          for name, change in {
              "same": "true",
              "detached": "git switch -q --detach",
          }.items():
              dir, id = task(f"unignored-{name}")
              run(desktop, f"cd {dir} && git add file && echo three > file && {change}")
              moved(desktop, f"to phone {dir}")
              run(phone, f"echo SECRET=phone > {dir}/.env")
              run(desktop, f"cd {dir} && git switch -qc topic && git commit -qm topic && echo node_modules/ > .gitignore && rm gone && mkdir deep && echo 1 > deep/1")
              state = f"cd {dir} && git status --porcelain=2 --branch && git for-each-ref && git diff HEAD && git diff --cached && cat .env && ls -A"
              before = run(phone, state)
              for _ in range(2):
                  status, out = move(desktop, f"to phone {dir}")
                  assert status == 1 and "\n.env\nNothing was changed on phone" in out, out
                  assert run(phone, state) == before
              run(phone, f"cd {dir} && ! git rev-parse -q --verify refs/worktree/pocketnix/before && mv .env ~/")
              moved(desktop, f"to phone {dir}")
              assert run(phone, f"cd {dir} && git symbolic-ref HEAD && cat deep/1 file") == "refs/heads/topic\n1\nthree\n"

      with subtest("a state the target held before goes there again"):
          dir, id = task("again")
          moved(desktop, f"to phone {dir}")
          run(phone, f"echo three > {dir}/file")
          moved(desktop, f"from phone {dir}")
          run(phone, f"echo two > {dir}/file")
          moved(desktop, f"from phone {dir}")
          run(desktop, f"grep -q two {dir}/file")

      with subtest("a transcript set aside keeps the files beside it"):
          dir, id = task("aside")
          beside = transcript(dir, id).removesuffix(".jsonl")
          run(desktop, f"mkdir {beside} && echo old > {beside}/agent-1.jsonl")
          moved(desktop, f"to phone {dir}")
          run(phone, f"echo phone | tee -a {beside}.jsonl > {beside}/agent-1.jsonl")
          run(desktop, f"echo desktop >> {beside}.jsonl")
          refused("diverged-conversation", desktop, f"to phone {dir}", phone, dir)
          run(phone, f"mv {beside}.jsonl {beside}.aside")
          moved(desktop, f"to phone {dir}")
          assert run(phone, f"cat {beside}/agent-1.jsonl {beside}.before-*/agent-1.jsonl") == "old\nphone\n"

      with subtest("an ignored directory isn't copied through a link out of the worktree"):
          dir, id = task("links")
          run(desktop, f"mkdir -p {dir}/node_modules/mine {dir}/node_modules/other && touch {dir}/node_modules/mine/new {dir}/node_modules/other/new")
          moved(desktop, f"to phone {dir}")
          run(phone, f"mkdir ~/mine {dir}/node_modules && ln -s ~/mine {dir}/node_modules/mine")
          out = moved(desktop, f"to phone --with node_modules {dir}")
          assert "kept phone's node_modules/mine, which differs" in out, out
          run(phone, f"test -z \"$(ls -A ~/mine)\" && test -L {dir}/node_modules/mine && test -e {dir}/node_modules/other/new")

      with subtest("a link above a selected ignored file isn't followed"):
          dir, id = task("parent-link")
          # A deleted tracked sibling makes git list config/.env rather than config/.
          run(desktop, f"cd {dir} && mkdir config && touch config/flag && git add config/flag && rm config/flag && echo SECRET=1 > config/.env")
          moved(desktop, f"to phone {dir}")
          run(phone, f"cd {dir} && mkdir ~/outside && echo config >> .git/info/exclude && ln -s ~/outside config")
          out = moved(desktop, f"to phone --with config/.env {dir}")
          assert "skipped config/.env" in out, out
          run(phone, f"test -L {dir}/config && test ! -e ~/outside/.env")

      with subtest("a copied file that the target doesn't ignore is pointed out"):
          dir, id = task("exclude")
          run(desktop, f"cd {dir} && echo '*.key' > .git/info/exclude && echo SECRET=1 > prod.key")
          assert "doesn't ignore" not in moved(desktop, f"to phone {dir}")
          run(phone, f"test ! -e {dir}/prod.key")
          assert "git on phone doesn't ignore prod.key" in moved(desktop, f"to phone --with prod.key {dir}")
          run(phone, f"echo prod.key >> {dir}/.git/info/exclude && echo three > {dir}/file")
          moved(desktop, f"from phone {dir}")

      with subtest("unsupported: a sparse checkout, also of the repository a linked worktree would join"):
          dir, id = task("sparse")
          moved(desktop, f"to phone {dir}")
          run(phone, f"cd {dir} && git sparse-checkout set sub")
          refused("unsupported", desktop, f"to phone {dir}", phone, dir)
          run(desktop, f"git -C {dir} worktree add -q {dir}-side")
          refused("unsupported", desktop, f"to phone --no-session {dir}-side", phone, f"{dir}-side")

      with subtest("the other machine can't name a place outside the conversations"):
          dir, id = task("names")
          moved(desktop, f"to phone {dir}")
          before = run(desktop, f"${snapshot} {dir}")
          for session in ("", "--no-session"):
              status, out = move(desktop, f"from phone {session} {dir}", "${lyingSsh}/bin:$PATH")
              assert status == 1 and "impossible name" in out, out
          assert run(desktop, f"${snapshot} {dir}") == before

      with subtest("nothing is left in the cache"):
          for machine in (desktop, phone):
              assert run(machine, "ls -A ~/.cache | grep task-move || true") == ""
    '';
  }
