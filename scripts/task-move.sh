#!/usr/bin/env bash
# Experimental. Moves a git worktree, with its staged, unstaged and untracked changes, and
# one Claude Code conversation to another machine at the same path over ssh, and back.
# docs/task-move.md is the guide. Both ends need bash, git, GNU tar and coreutils, and
# nothing else: this file runs its functions on either side by sending itself to a bash.
set -euo pipefail
shopt -s nullglob dotglob

# For a person, so on stderr: a function's stdout is data for the other side.
say() { printf '%s\n' "$*" >&2 || true; }
# A refusal leaves the target as it was. Tests match the token.
refuse() { say "refused: $1: $2"; exit 1; }
fail() { say "failed: $*"; exit 1; }

usage() {
  [[ $# == 0 ]] || say "$*"
  say 'usage: task-move.sh to   <host> [options] [<dir>]    send this worktree to <host>
       task-move.sh from <host> [options] [<dir>]    bring it from <host> to here

  --session <id>   the conversation to move (default: the newest one of <dir>)
  --no-session     move the worktree alone
  --with <path>    also copy this ignored file or directory (repeatable)'
  exit 2
}

# A move runs no hooks, and no fsmonitor, which is a program the configuration names.
# A split index would be written beside the real one, whatever GIT_INDEX_FILE says.
git() {
  command git -c core.hooksPath=/dev/null -c core.fsmonitor=false -c core.splitIndex=false \
    -c core.untrackedCache=false -c core.safecrlf=false -c advice.addEmbeddedRepo=false "$@"
}

if type -P git >/dev/null; then
  mapfile -t vars < <(git rev-parse --local-env-vars)
  unset "${vars[@]}" vars
fi
# Keeps git from refreshing an index it was only asked to read.
export GIT_OPTIONAL_LOCKS=0

tmp=
# What `finish` has to undo or explain, by how far `unpack` came, and what `unpack` tells it.
# Global, since bash drops a function's locals before the trap when `set -e` ends it.
stage='' dir='' common='' kind='' tip='' ref='' head='' added='' moved='' repo=() made=() undo=() new=()
scratch() {
  [[ -z $tmp ]] || return 0
  # Not /tmp, which may be memory.
  local base=${XDG_CACHE_HOME:-$HOME/.cache}
  mkdir -p -- "$base"
  tmp=$(mktemp -d "$base/task-move.XXXXXXXX")
  trap finish EXIT
  trap 'exit 1' INT TERM HUP
}

finish() {
  local status=$?
  set +e
  case $stage in
    made) unmake; say "Nothing was changed on $me." ;;
    replaced) if (restore) >&2; then say "Nothing was changed on $me."; else halfway; fi ;;
    writing) halfway ;;
    worktree) say "The worktree is on $me, but not everything else: run the same command again to finish." ;;
  esac
  rm -rf -- "$tmp"
  exit "$status"
}

halfway() {
  say "$dir on $me may be half updated. What it held is kept there as refs/worktree/pocketnix/before
(git stash apply --index refs/worktree/pocketnix/before), and the copy on $them is whole."
}

tools() {
  type -P git >/dev/null || refuse missing-tool "git isn't installed on $me"
  [[ $(tar --version 2>/dev/null || true) == *'GNU tar'* ]] || refuse missing-tool "GNU tar isn't installed on $me"
}

put() { printf '%s\0' "$@"; }

# The store is sent relative to the home if it's in it, since the homes may differ.
store_dir() { if [[ $1 == /* ]]; then echo "$1"; else echo "$HOME/$1"; fi; }

# field <json> <name>: a string or number of it into $field. Not a JSON parser.
field() {
  local re="\"$2\"[[:space:]]*:[[:space:]]*(\"([^\"]*)\"|([0-9]+))"
  field=
  if [[ $1 =~ $re ]]; then field=${BASH_REMATCH[2]}${BASH_REMATCH[3]}; fi
}

# running <store> <session> <dir>: refuses if a live Claude has the conversation or the worktree open.
running() {
  local file json pid cwd stat fields
  for file in "$1"/sessions/*.json; do
    json=$(cat -- "$file" 2>/dev/null) || continue
    field "$json" cwd; cwd=$field
    field "$json" sessionId
    [[ ( -n $2 && $field == "$2" ) || $cwd == "$3" || $cwd == "$3"/* ]] || continue
    field "$json" pid; pid=$field
    [[ $pid =~ ^[0-9]+$ && -e /proc/$pid ]] || continue
    # The pid may be another process's by now: compare the start time, counted after the
    # command's name, which may hold spaces.
    field "$json" procStart
    if [[ $field =~ ^[0-9]+$ ]]; then
      stat=$(cat "/proc/$pid/stat" 2>/dev/null) || continue
      read -ra fields <<<"${stat##*) }"
      [[ ${fields[19]-} == "$field" ]] || continue
    fi
    refuse running "Claude Code is running on $me (pid $pid) in $cwd. Exit it there first"
  done
}

# whole <git arguments that name a repository>: refuses one without all its objects or files.
whole() {
  [[ $(git "$@" rev-parse --is-shallow-repository) == false ]] ||
    refuse unsupported "the repository on $me is a shallow clone (git fetch --unshallow)"
  [[ -z $(git "$@" config --get-regexp '^(extensions\.partialclone|remote\..*\.promisor)$' || true) ]] ||
    refuse unsupported "the repository on $me is a partial clone"
  # `git worktree add` hands it on to the new worktree.
  [[ $(git "$@" config --type=bool --get core.sparseCheckout || true) != true ]] ||
    refuse unsupported "the repository on $me has a sparse checkout (git sparse-checkout disable)"
}

# state <dir> <index> [<object directory>]: the worktree's state into $ref $head $staged $work,
# leaving an index that holds $work in <index>. With an object directory, which must
# have the repository's as an alternate, the repository isn't written to.
state() {
  local real
  ref=$(git -C "$1" symbolic-ref -q HEAD) || ref=-
  head=$(git -C "$1" rev-parse --verify 'HEAD^{commit}')
  real=$(git -C "$1" rev-parse --absolute-git-dir)/index
  rm -f -- "$2"
  # With its time, by which git knows which entries it can't trust without reading the file.
  if [[ -e $real ]]; then cp --preserve=timestamps -- "$real" "$2"; fi
  local -x GIT_INDEX_FILE=$2
  if [[ -n ${3-} ]]; then local -x GIT_OBJECT_DIRECTORY=$3; fi
  staged=$(git -C "$1" write-tree)
  git -C "$1" -c add.ignoreErrors=false add -A ||
    refuse unsupported "git can't take in every file of $1 on $me"
  work=$(git -C "$1" write-tree)
}

# objects <dir>: a scratch repository that can read <dir>'s objects, into $objects.
objects() {
  local common
  common=$(git -C "$1" rev-parse --path-format=absolute --git-common-dir)
  objects=$tmp/objects.git
  [[ ! -e $objects ]] || return 0
  git init -q --bare --template= --object-format="$(git -C "$1" rev-parse --show-object-format)" "$objects"
  printf '%s\n' "$common/objects" >"$objects/objects/info/alternates"
}

# inspect <dir>: the state of a worktree that can be moved or replaced, or a refusal.
inspect() {
  local at=(-C "$1") dir_git mark tree
  dir_git=$(git "${at[@]}" rev-parse --absolute-git-dir)
  git "${at[@]}" rev-parse -q --verify 'HEAD^{commit}' >/dev/null ||
    refuse unsupported "$1 on $me has no commit yet"
  whole "${at[@]}"
  for mark in MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD BISECT_LOG rebase-merge rebase-apply sequencer; do
    [[ ! -e $dir_git/$mark ]] ||
      refuse unfinished "$1 on $me is in the middle of a merge, rebase, cherry-pick, revert or bisect ($mark)"
  done
  [[ ! -e $dir_git/index.lock ]] ||
    refuse unfinished "another git command is running in $1 on $me, or left $dir_git/index.lock"
  [[ -z $(git "${at[@]}" ls-files -u) ]] || refuse unfinished "$1 on $me has conflicts to resolve"
  [[ $(git "${at[@]}" ls-files -v | cut -c1 | sort -u) != *[Sa-z]* ]] ||
    refuse unsupported "$1 on $me has files marked skip-worktree or assume-unchanged (git ls-files -v)"
  objects "$1"
  state "$1" "$tmp/index" "$objects/objects"
  for tree in "$staged" "$work"; do
    mark=$(GIT_OBJECT_DIRECTORY=$objects/objects git "${at[@]}" ls-tree -r "$tree" | cut -c1-6 | sort -u)
    [[ $mark != *160000* ]] || refuse unsupported "$1 on $me has a submodule or another repository in it"
  done
}

# describe <dir> <store> <session, "-" for none, or "" for the newest>: what the source would send,
# then its ignored files as `du` prints them.
describe() {
  local dir=$1 store session=$3 project='' size='' time='' top at common='' files file last=/
  tools
  [[ -d $dir ]] || { say "there is no directory $dir on $me"; exit 3; }
  top=$(git -C "$dir" rev-parse --show-toplevel 2>/dev/null) || top=
  [[ $top == "$dir" ]] || { say "$dir on $me isn't the top of a git work tree${top:+; $top is}"; exit 3; }
  [[ $dir != *[\'\"\\[:cntrl:]]* ]] ||
    refuse unsupported "the path $dir has a quote, backslash or control character"
  scratch
  store=$(store_dir "$2")
  conversation
  running "$store" "$session" "$dir"
  inspect "$dir"
  at=(-C "$dir")
  if [[ $(git "${at[@]}" rev-parse --absolute-git-dir) != $(git "${at[@]}" rev-parse --path-format=absolute --git-common-dir) ]]; then
    common=$(git "${at[@]}" rev-parse --path-format=absolute --git-common-dir)
  fi
  files=$(
    export GIT_OBJECT_DIRECTORY=$objects/objects
    { git "${at[@]}" diff-tree -r -z --no-renames --name-only "$head" "$staged"
      git "${at[@]}" diff-tree -r -z --no-renames --name-only "$head" "$work"; } | sort -zu | tr -dc '\0' | wc -c
  )
  put task-move "$ref" "$head" "$staged" "$work" "$common" "$files" "$project" "$session" "$size" "$time"
  cd -- "$dir"
  # git names a directory and then, in some cases, what is in it.
  git ls-files -z -o -i --exclude-standard --directory |
    while IFS= read -rd '' file; do
      [[ $file != "$last"* ]] || continue
      if [[ $file == */ ]]; then last=$file; fi
      put "$file"
    done >"$tmp/ignored"
  [[ ! -s $tmp/ignored ]] || du -shl0 --files0-from="$tmp/ignored" 2>/dev/null || true
}

# The conversation `describe` was asked for, into its $project, $session, $size and $time.
conversation() {
  local found=() file newest=
  [[ $session != - ]] || { session=; return 0; }
  project=${dir//[^a-zA-Z0-9]/-}
  if [[ -z $session ]]; then
    for file in "$store/projects/$project"/????????-????-????-????-????????????.jsonl; do
      if [[ -z $newest || $file -nt $newest ]]; then newest=$file; fi
    done
    [[ -n $newest ]] || refuse no-conversation \
      "no Claude Code conversation of $dir on $me. Name one with --session <id>, or move the worktree alone with --no-session"
    session=${newest##*/}
    session=${session%.jsonl}
  elif [[ ! -f $store/projects/$project/$session.jsonl ]]; then
    found=("$store"/projects/*/"$session.jsonl")
    [[ ${#found[@]} == 1 ]] || refuse no-conversation \
      "${#found[@]} project directories on $me have the conversation $session. Name another with --session <id>, or move the worktree alone with --no-session"
    project=${found[0]%/*}
    project=${project##*/}
  fi
  found=("$store/projects/$project/$session.jsonl")
  if [[ -d ${found[0]%.jsonl} ]]; then found+=("${found[0]%.jsonl}"); fi
  size=$(du -shc -- "${found[@]}" | tail -n 1 | cut -f 1)
  time=$(stat -c %Y -- "${found[0]}")
}

# probe <dir> <the source's common dir if it's a linked worktree> <ref> <store> <project> <session>:
# what the target has.
probe() {
  local dir=$1 common=$2 store project=$5 session=$6 kind=absent at=() line path='' holder='' tip='' file
  local elsewhere='' size='' hash='' entries want=$3
  tools
  scratch
  store=$(store_dir "$4")
  running "$store" "$session" "$dir"
  ref='' head='' staged='' work=''
  [[ $(realpath -m -- "$dir") == "$dir" ]] ||
    refuse unsupported "$dir on $me is really $(realpath -m -- "$dir"), and a conversation is found by its directory's real path"
  if [[ -e $dir || -L $dir ]]; then
    [[ -d $dir ]] || refuse occupied "$dir on $me isn't a directory"
    entries=("$dir"/*)
    if [[ ${#entries[@]} -gt 0 ]]; then
      [[ $(git -C "$dir" rev-parse --show-toplevel 2>/dev/null || true) == "$dir" ]] ||
        refuse occupied "$dir on $me has files in it and isn't the top of a git work tree. Move it aside there"
      kind=worktree
      at=(-C "$dir")
      inspect "$dir"
    fi
  fi
  if [[ $kind == absent && -n $common ]] &&
    [[ $(git --git-dir="$common" rev-parse --path-format=absolute --git-common-dir 2>/dev/null || true) == "$common" ]]; then
    kind=linkable
    at=(--git-dir="$common")
    whole "${at[@]}"
  fi
  if [[ $kind != absent && $want != - ]]; then
    tip=$(git "${at[@]}" rev-parse -q --verify "$want^{commit}") || tip=
    git "${at[@]}" worktree list --porcelain -z >"$tmp/worktrees"
    while IFS= read -rd '' line; do
      case $line in
        'worktree '*) path=${line#worktree } ;;
        "branch $want") [[ $path == "$dir" ]] || holder=$path ;;
      esac
    done <"$tmp/worktrees"
  fi
  if [[ -n $session ]]; then
    for file in "$store"/projects/*/"$session.jsonl"; do
      [[ $file == "$store/projects/$project/$session.jsonl" ]] || elsewhere=$file
    done
    file=$store/projects/$project/$session.jsonl
    if [[ -e $file ]]; then
      size=$(stat -c %s -- "$file")
      hash=$(sha256sum <"$file")
      hash=${hash%% *}
    fi
  fi
  put task-move "$kind" "$ref" "$head" "$staged" "$work" "$tip" "$holder" "$elsewhere" "$size" "$hash"
  [[ $kind == absent ]] || git "${at[@]}" rev-list --no-walk --all | tr '\n' '\0'
}

# held <state file> <ref> <head> [<staged> <work>]: whether the worktree is known to have been in it.
held() {
  local line want=$2$'\t'$3$'\t'
  [[ -e $1 ]] || return 1
  [[ $# == 3 ]] || want+=$4$'\t'$5
  while IFS= read -r line; do
    if [[ $line == "$want" || ( $# == 3 && $line == "$want"* ) ]]; then return 0; fi
  done <"$1"
  return 1
}

# common_commits <dir>: of the commits on stdin, NUL-separated, those that <dir>'s repository has.
common_commits() {
  local type id
  tr '\0' '\n' | git -C "$1" cat-file --batch-check='%(objecttype) %(objectname)' |
    while read -r type id; do
      if [[ $type == commit ]]; then echo "$id"; fi
    done
}

# judge <dir> <ref> <head> <staged> <work> <store> <project> <session>, with `probe`'s output on
# stdin: refuses a target that would lose something. Prints the number of commits the target
# lacks, and whether the worktree and the conversation are new, older or the same there.
judge() {
  local dir=$1 p log worktree=older conversation=new file hash clean
  scratch
  mapfile -d '' -t p
  local kind=${p[1]} there_ref=${p[2]} there_head=${p[3]} there_staged=${p[4]} there_work=${p[5]}
  local tip=${p[6]} holder=${p[7]} elsewhere=${p[8]} size=${p[9]} there_hash=${p[10]}
  log=$(git -C "$dir" rev-parse --absolute-git-dir)/pocketnix-task-move

  if [[ $kind != worktree ]]; then
    worktree=new
  elif [[ "$there_ref $there_head $there_staged $there_work" == "$2 $3 $4 $5" ]]; then
    worktree=same
  elif ! held "$log" "$there_ref" "$there_head" "$there_staged" "$there_work"; then
    clean=$(git -C "$dir" rev-parse -q --verify "$there_head^{tree}") || clean=
    if [[ $there_ref != "$2" || $there_staged != "$clean" || $there_work != "$clean" ]] ||
      ! git -C "$dir" merge-base --is-ancestor "$there_head" "$3" 2>/dev/null; then
      refuse diverged "$dir on $them has changes or commits that $me never had. Compare it with $me's, then commit, stash or remove by hand what one of them has"
    fi
  fi
  if [[ $2 != - && $kind != absent ]]; then
    [[ -z $holder ]] || refuse branch-in-use "$holder on $them has ${2#refs/heads/} checked out. Switch it to another branch there"
    if [[ -n $tip && $there_ref != "$2" ]] && ! held "$log" "$2" "$tip"; then
      git -C "$dir" merge-base --is-ancestor "$tip" "$3" 2>/dev/null ||
        refuse diverged "the branch ${2#refs/heads/} on $them has commits that $me's never had. Merge or rename one of them by hand"
    fi
  fi

  if [[ -n $8 ]]; then
    file=$(store_dir "$6")/projects/$7/$8.jsonl
    [[ -z $elsewhere ]] || refuse diverged-conversation \
      "the conversation is on $them under another directory, $elsewhere. Move that file aside there"
    if [[ -n $size ]]; then
      conversation=older
      hash=$(head -c "$size" -- "$file" | sha256sum)
      [[ $(stat -c %s -- "$file") -ge $size && ${hash%% *} == "$there_hash" ]] || refuse diverged-conversation \
        "$them's conversation $8 went on after the two were the same. Rename the one you don't want to keep, $8.jsonl in projects/$7 of Claude's directory on $them or on $me"
      [[ $(stat -c %s -- "$file") != "$size" ]] || conversation=same
    fi
  fi

  common_commits "$dir" < <(put "${p[@]:11}") >"$tmp/common"
  { echo "$3"; while read -r hash; do echo "^$hash"; done <"$tmp/common"; } >"$tmp/range"
  put task-move "$(git -C "$dir" rev-list --count --stdin <"$tmp/range")" "$worktree" "$conversation"
}

# stash_commit <git arguments> -- <head> <staged> <work>: a commit in the shape of a stash, that
# `git stash apply --index` takes.
stash_commit() {
  local at=() index
  while [[ $1 != -- ]]; do at+=("$1"); shift; done
  local -x GIT_AUTHOR_NAME=task-move GIT_AUTHOR_EMAIL=task-move@localhost GIT_AUTHOR_DATE='@0 +0000'
  local -x GIT_COMMITTER_NAME=task-move GIT_COMMITTER_EMAIL=task-move@localhost GIT_COMMITTER_DATE='@0 +0000'
  index=$(git "${at[@]}" commit-tree -p "$2" -m 'task-move: index' "$3")
  git "${at[@]}" commit-tree -p "$2" -p "$index" -m 'task-move: worktree' "$4"
}

# pack <dir> <ref> <head> <staged> <work> <store> <project> <session> <ignored path>..., with
# `probe`'s output on stdin: the payload, from the state `judge` saw.
pack() {
  local dir=$1 was="$2 $3 $4 $5" store project=$7 session=$8 p out log url commit have
  store=$(store_dir "$6")
  shift 8
  scratch
  mapfile -d '' -t p
  out=$tmp/payload
  mkdir -- "$out"
  running "$store" "$session" "$dir"
  inspect "$dir"
  [[ "$ref $head $staged $work" == "$was" ]] || fail "$dir on $me changed meanwhile. Run the command again"

  commit=$(stash_commit --git-dir="$objects" -- "$head" "$staged" "$work")
  git --git-dir="$objects" update-ref refs/task-move "$commit"
  common_commits "$dir" < <(put "${p[@]:11}") >"$tmp/common"
  # The target has this very commit if it held this state before, and git makes no empty bundle.
  { echo refs/task-move; while read -r have; do [[ $have == "$commit" ]] || echo "^$have"; done <"$tmp/common"; } |
    git --git-dir="$objects" bundle create -q "$out/task.bundle" --stdin
  put "$ref" "$head" "$staged" "$work" >"$out/state"

  # Recorded before it is sent: the source did hold this state, whatever comes of the move.
  log=$(git -C "$dir" rev-parse --absolute-git-dir)/pocketnix-task-move
  held "$log" "$ref" "$head" "$staged" "$work" ||
    printf '%s\t%s\t%s\t%s\n' "$ref" "$head" "$staged" "$work" >>"$log"
  cp -- "$log" "$out/log"

  url=$(git -C "$dir" config --get remote.origin.url) || url=
  # A password or token: `user:password@`, or any user at all over http.
  if [[ $url =~ ^[a-zA-Z0-9+.-]+://[^/@]*:[^/]*@ || $url =~ ^https?://[^/]*@ ]]; then url=; fi
  printf %s "$url" >"$out/origin"

  if [[ -n $session ]]; then
    mkdir -p -- "$out/session/$project"
    cp -r --preserve=timestamps -- "$store/projects/$project/$session.jsonl" "$out/session/$project/"
    if [[ -d $store/projects/$project/$session ]]; then
      cp -r --preserve=timestamps -- "$store/projects/$project/$session" "$out/session/$project/"
    fi
  fi
  if [[ $# -gt 0 ]]; then
    put "$@" >"$out/extra"
    tar -C "$dir" -cf "$out/extra.tar" -- "$@"
  fi

  running "$store" "$session" "$dir"
  state "$dir" "$tmp/index" "$objects/objects"
  [[ "$ref $head $staged $work" == "$was" ]] || fail "$dir on $me changed while it was packed. Run the command again"
  : >"$out/end"
  cd -- "$out"
  # `end` last: without it the other side knows the payload was cut.
  local names=(*)
  for p in "${!names[@]}"; do if [[ ${names[p]} == end ]]; then unset "names[p]"; fi; done
  tar -cf - -- "${names[@]}" end
}

# unblocked <old work tree> <new work tree>: refuses if an ignored file of $dir is where the new one
# puts something. git would overwrite it without a word.
unblocked() {
  local path part rest blocked=()
  git -C "$dir" diff-tree -r -z --no-renames --name-only --diff-filter=A "$1" "$2" >"$tmp/added"
  while IFS= read -rd '' path; do
    part='' rest=$path
    while [[ -n $rest ]]; do
      part+=${rest%%/*}
      if [[ $rest == */* ]]; then rest=${rest#*/}; else rest=; fi
      [[ -e $dir/$part || -L $dir/$part ]] || break
      if [[ -d $dir/$part && ! -L $dir/$part ]]; then
        if [[ -z $rest && -n $(GIT_INDEX_FILE=$tmp/old.index git -C "$dir" --literal-pathspecs ls-files -o -- "$part") ]]; then
          blocked+=("$part/")
        fi
      else
        git -C "$dir" rev-parse -q --verify "$1:$part" >/dev/null || blocked+=("$part")
        break
      fi
      part+=/
    done
  done <"$tmp/added"
  [[ ${#blocked[@]} == 0 ]] || refuse blocked \
    "these ignored files in $dir on $me are where the task has files of its own. Move them aside:$(printf '\n  %q' "${blocked[@]}" | sort -u)"
}

# Puts back the branch that `unpack` moved.
unmove() {
  [[ -n $moved ]] || return 0
  if [[ -n $tip ]]; then git "${repo[@]}" update-ref "$1" "$tip" "$2"; else git "${repo[@]}" update-ref -d "$1" "$2"; fi
}

# Puts back the state that `unpack` replaced, which is in $undo. Fails if the worktree isn't in it then.
restore() {
  GIT_INDEX_FILE=$tmp/old.index git -C "$dir" read-tree -m -u "${new[3]}" "${undo[3]}" || return
  git -C "$dir" read-tree "${undo[2]}" || return
  git -C "$dir" update-index -q --refresh >/dev/null
  if [[ ${undo[0]} == - ]]; then
    git -C "$dir" update-ref --no-deref HEAD "${undo[1]}" || return
  else
    git -C "$dir" symbolic-ref HEAD "${undo[0]}" || return
  fi
  unmove "${new[0]}" "${new[1]}" || return
  state "$dir" "$tmp/index" "$objects/objects"
  [[ "$ref $head $staged $work" == "${undo[*]:0:4}" ]] || return
  restore_before
}

restore_before() {
  if [[ -n ${undo[4]} ]]; then
    git -C "$dir" update-ref refs/worktree/pocketnix/before "${undo[4]}"
  else
    git -C "$dir" update-ref -d refs/worktree/pocketnix/before
  fi
}

# Undoes what `create` did to have a worktree at $dir.
unmake() {
  local parent
  if [[ $kind == linkable ]]; then
    # Not one that was registered here before, which is why `git worktree add` refused.
    [[ -z $added ]] || git --git-dir="$common" worktree remove --force "$dir"
    unmove "${new[0]}" "${new[1]}"
  else
    rm -rf -- "${dir:?}"/*
  fi
  for parent in "${made[@]}"; do rmdir -- "$parent" 2>/dev/null; done
  # It was an empty directory, which `git worktree remove` takes along.
  [[ ${#made[@]} -gt 0 ]] || mkdir -p -- "$dir"
}

# create: a worktree at $dir, which is absent or empty, with nothing checked out.
create() {
  local parent=$dir url
  while [[ ! -e $parent ]]; do made+=("$parent"); parent=$(dirname -- "$parent"); done
  if [[ $kind == linkable ]]; then
    # The objects first: the worktree starts at the new commit.
    git "${repo[@]}" bundle unbundle "$tmp/in/task.bundle" >/dev/null
    stage=made
    git "${repo[@]}" worktree add -q --no-checkout --detach "$dir" "$head"
    added=1
  else
    stage=made
    git init -q --object-format="$([[ ${#head} == 64 ]] && echo sha256 || echo sha1)" "$dir"
    git "${repo[@]}" bundle unbundle "$tmp/in/task.bundle" >/dev/null
    url=$(<"$tmp/in/origin")
    if [[ -n $url ]]; then git "${repo[@]}" remote add -- origin "$url"; fi
  fi
}

# unpack <sha256 of probe's output> <probe's arguments>, with the payload on stdin.
unpack() {
  local hash=$1 store project=$6 session=$7 p gitdir before='' line count=0
  dir=$2 common=$3
  shift
  store=$(store_dir "$4")
  tools
  scratch
  mkdir -- "$tmp/in"
  (umask 077 && tar -x --no-same-owner -C "$tmp/in" -f -) ||
    fail "what $them sent didn't arrive whole. Nothing was changed on $me"
  cat >/dev/null
  [[ -e $tmp/in/end ]] || fail "what $them sent isn't complete. Nothing was changed on $me"

  probe "$@" >"$tmp/probe"
  [[ $(sha256sum <"$tmp/probe") == "$hash "* ]] ||
    refuse changed "$dir, its repository or the conversation on $me changed meanwhile. Run the command again"
  mapfile -d '' -t p <"$tmp/probe"
  local old="${p[2]} ${p[3]} ${p[4]} ${p[5]}"
  kind=${p[1]} tip=${p[6]}
  mapfile -d '' -t new <"$tmp/in/state"

  if [[ $kind == worktree && $old == "${new[*]}" ]]; then
    : # The worktree is the same already.
  else
    if [[ $kind == linkable ]]; then repo=(--git-dir="$common"); else repo=(-C "$dir"); fi
    if [[ $kind == worktree ]]; then
      git "${repo[@]}" bundle unbundle "$tmp/in/task.bundle" >/dev/null
      # Now with its objects in the repository, for `before`.
      state "$dir" "$tmp/old.index"
      [[ "$ref $head $staged $work" == "$old" ]] || refuse changed "$dir on $me changed meanwhile. Run the command again"
      unblocked "$work" "${new[3]}"
      before=$(stash_commit "${repo[@]}" -- "$head" "$staged" "$work")
      undo=("$ref" "$head" "$staged" "$work" "$(git "${repo[@]}" rev-parse -q --verify refs/worktree/pocketnix/before || true)")
      local old_clean
      old_clean=$(git "${repo[@]}" rev-parse "$head^{tree}")
      [[ $staged$work != "$old_clean$old_clean" ]] || old_clean=1
    fi
    ref=${new[0]} head=${new[1]} staged=${new[2]} work=${new[3]}
    [[ $kind == worktree ]] || create
    if [[ $ref != - ]]; then
      # Locks the ref and lets go: what would fail later, such as a branch named like its directory, fails here.
      printf 'start\nupdate %s %s %s\nprepare\nabort\n' "$ref" "$head" "${tip:-${head//?/0}}" |
        git "${repo[@]}" update-ref --stdin >/dev/null ||
        refuse changed "git on $me can't set ${ref#refs/heads/}"
    fi

    # From here to the state file a signal or a lost connection must not stop it half way.
    trap '' INT TERM HUP PIPE
    if [[ $kind == worktree ]]; then
      git "${repo[@]}" update-ref refs/worktree/pocketnix/before "$before"
      stage=writing
      if ! GIT_INDEX_FILE=$tmp/old.index git -C "$dir" read-tree -m -u "${undo[3]}" "$work"; then
        state "$dir" "$tmp/index"
        [[ "$ref $head $staged $work" != "$old" ]] || stage=
        [[ -n $stage ]] || restore_before
        [[ -n $stage ]] || refuse changed "git on $me couldn't replace the files in $dir, and left them as they were"
        exit 1
      fi
      stage=replaced
    else
      GIT_INDEX_FILE=$tmp/new.index git -C "$dir" read-tree -m -u "$work"
    fi
    git -C "$dir" read-tree "$staged"
    git -C "$dir" update-index -q --refresh >/dev/null || true
    if [[ $ref == - ]]; then
      git -C "$dir" update-ref --no-deref -m task-move HEAD "$head"
    else
      git -C "$dir" update-ref -m task-move "$ref" "$head" "${tip:-${head//?/0}}"
      moved=1
      git -C "$dir" symbolic-ref -m task-move HEAD "$ref"
    fi
    objects "$dir"
    state "$dir" "$tmp/index" "$objects/objects"
    if [[ "$ref $head $staged $work" != "${new[*]}" ]]; then
      say "git on $me doesn't see what $them has: these differ, by a filter, line-ending, file mode or ignore setting that isn't the same on both, or are files on $me that the task doesn't ignore any more. Make the settings the same, or move those files aside."
      GIT_OBJECT_DIRECTORY=$objects/objects git -C "$dir" diff-tree -r --name-only "${new[3]}" "$work" | head -n 20 >&2 || true
      exit 1
    fi
  fi
  gitdir=$(git -C "$dir" rev-parse --absolute-git-dir)
  cp -- "$tmp/in/log" "$gitdir/pocketnix-task-move.new"
  mv -f -- "$gitdir/pocketnix-task-move.new" "$gitdir/pocketnix-task-move"
  stage=worktree
  trap 'exit 1' INT TERM HUP
  trap - PIPE
  if [[ -n $before && $old_clean != 1 ]]; then
    say "The uncommitted changes it replaced are kept on $me as refs/worktree/pocketnix/before."
  fi

  if [[ -e $tmp/in/extra ]]; then
    local extra part rest skip=(--anchored --no-wildcards) unusual=()
    mapfile -d '' -t extra <"$tmp/in/extra"
    # A link that is there already is kept, and tar would write through it, out of the worktree.
    shopt -s globstar
    for p in "${extra[@]%/}"; do
      part='' rest=$p
      while [[ -n $rest ]]; do
        part+=${rest%%/*}
        if [[ -L $dir/$part ]]; then
          say "kept $me's $(shown "$part") link; skipped $(shown "$p")"
          skip+=("--exclude=$p")
          continue 2
        fi
        [[ $rest == */* ]] || break
        part+=/ rest=${rest#*/}
      done
      for line in "$dir/$p"/**; do
        [[ -L $line ]] || continue
        line=${line#"$dir/"}
        # tar's -X takes a name per line.
        if [[ $line == *$'\n'* ]]; then unusual+=("--exclude=$line"); else printf '%s\n' "$line"; fi
      done
    done >"$tmp/links"
    tar -x --skip-old-files --no-same-owner --no-same-permissions "${skip[@]}" "${unusual[@]}" -X "$tmp/links" \
      -C "$dir" -f "$tmp/in/extra.tar"
    # What was there and kept is all that can differ. LC_ALL for tar's wording.
    LC_ALL=C tar -d --quoting-style=literal "${skip[@]}" -C "$dir" -f "$tmp/in/extra.tar" >"$tmp/differs" 2>/dev/null || true
    while IFS= read -r line; do
      case $line in
        *': Contents differ' | *': Size differs' | *': File type differs' | *': Symlink differs') ;;
        *) continue ;;
      esac
      count=$((count + 1))
      [[ $count -gt 20 ]] || say "kept $me's $(shown "${line%: *}"), which differs"
    done <"$tmp/differs"
    [[ $count -le 20 ]] || say "kept $((count - 20)) more of $me's files, which differ"
    git -C "$dir" --literal-pathspecs ls-files -z -o --exclude-standard --directory -- "${extra[@]%/}" >"$tmp/unignored"
    while IFS= read -rd '' line; do
      say "git on $me doesn't ignore $(shown "$line"), so it would be committed there and go along with the next move. Add it to $(git -C "$dir" rev-parse --path-format=absolute --git-path info/exclude) there"
    done <"$tmp/unignored"
  fi

  if [[ -d $tmp/in/session ]]; then
    umask 077
    local from=$tmp/in/session/$project to=$store/projects/$project
    mkdir -p -- "$to"
    # The transcript last, under a name Claude doesn't read until it's whole.
    if [[ -d $to/$session && ! -e $to/$session.jsonl ]]; then
      # What belongs to a transcript that was set aside, as `judge` asks for.
      p=$to/$session.before-$(date +%s)
      mv -T -- "$to/$session" "$p"
      say "Kept $me's older files of the conversation as $p"
    fi
    if [[ -d $from/$session ]]; then
      mkdir -p -- "$to/$session"
      cp -r --no-preserve=mode --preserve=timestamps -- "$from/$session/." "$to/$session/"
    fi
    cp --no-preserve=mode --preserve=timestamps -- "$from/$session.jsonl" "$to/.task-move.$$"
    mv -f -- "$to/.task-move.$$" "$to/$session.jsonl"
  fi
  stage=
}

# A name to print: as it is, or quoted if it could move the cursor.
shown() { if [[ $1 == *[[:cntrl:]]* ]]; then printf %q "$1"; else printf %s "$1"; fi; }

plural() { if [[ $1 == 1 ]]; then echo "$1 $2"; else echo "$1 $2s"; fi; }

# at <here|there> <function> <argument>...: runs it on that side, with this stdin and stdout.
# bash reads a script on a pipe byte by byte, so what follows the call line is the function's
# stdin, and a login shell of any kind only ever sees `bash -s`.
at() {
  local me=$here them=$there shell=(bash -s)
  if [[ $1 == there ]]; then
    me=$there them=$here
    shell=(ssh -C -T -- "$there" bash -s)
  fi
  shift
  {
    echo TASK_MOVE_FAR=1
    cat -- "$self"
    printf 'me=%q them=%q\n' "$me" "$them"
    printf '%q ' "$@"
    printf '; exit\n'
    cat
  } | "${shell[@]}"
}

# ended <status>: ends after a side that failed, which has said why unless it never ran.
ended() {
  case $1 in
    3) exit 2 ;; # `describe` was given a wrong directory. A 2 may be tar's.
    127) fail "bash or ssh not found" ;;
    255) fail "ssh $there failed" ;;
    *) exit 1 ;;
  esac
}

# ask: the numbers the user picks, as paths into $with.
ask() {
  local line n picked
  while :; do
    printf 'Copy which? Numbers, or Enter for none: '
    read -r line || line=
    with=() picked=1
    for n in ${line//,/ }; do
      if [[ $n =~ ^[0-9]{1,6}$ && $((10#$n)) -ge 1 && $((10#$n)) -le ${#ignored[@]} ]]; then
        with+=("${ignored[$((10#$n - 1))]}")
      else
        picked=
      fi
    done
    [[ -z $picked ]] || return 0
  done
}

main() {
  local self here='this machine' there='' src=here tgt=there dir='' session='' store with=() asked='' d p j
  local ignored=() sizes=() i w hash where resume args
  self=$(realpath -- "${BASH_SOURCE[0]:-/nonexistent}" 2>/dev/null) || self=
  [[ -f $self && -r $self ]] || fail "save this script to a file and run that: it sends itself to the other machine"

  case ${1-} in
    to) ;;
    from) src=there tgt=here ;;
    *) usage ;;
  esac
  shift
  while [[ $# -gt 0 ]]; do
    case $1 in
      --session) [[ ${2-} =~ ^[A-Za-z0-9_-]+$ && $2 != - ]] || usage '--session needs an id'; session=$2; shift ;;
      --no-session) session=- ;;
      --with) [[ -n ${2-} ]] || usage '--with needs a path'; with+=("$2"); asked=1; shift ;;
      -*) usage "unknown option $1" ;;
      *) if [[ -z $there ]]; then there=$1; elif [[ -z $dir ]]; then dir=$1; else usage "one directory at a time"; fi ;;
    esac
    shift
  done
  [[ -n $there ]] || usage 'which host?'
  # Resolved here also for `from`, where it may not exist yet.
  dir=$(realpath -m -- "${dir:-.}")

  store=$(realpath -ms -- "${CLAUDE_CONFIG_DIR:-$HOME/.claude}")
  [[ $store != *[\'\"\\\$\`[:cntrl:]]* ]] || fail "the path $store has a quote, backslash, dollar sign or control character"
  store=${store#"$(realpath -ms -- "$HOME")"/}
  resume=
  if [[ $store == /* ]]; then resume="CLAUDE_CONFIG_DIR=\"$store\" "
  elif [[ $store != .claude ]]; then resume="CLAUDE_CONFIG_DIR=\"\$HOME/$store\" "; fi

  scratch
  echo 'task-move is experimental. Nothing here is deleted.'
  at "$src" describe "$dir" "$store" "$session" </dev/null >"$tmp/describe" || ended $?
  mapfile -d '' -t d <"$tmp/describe"
  if [[ $src == here ]]; then where=$there; else where=$here; fi
  noise "$src" "${d[0]-}"
  local ref=${d[1]} head=${d[2]} staged=${d[3]} work=${d[4]} common=${d[5]} project=${d[7]}
  # They name files in Claude's directory, and may come from the other machine.
  [[ ${d[8]} =~ ^[A-Za-z0-9_-]*$ && $project != */* && $project != . && $project != .. ]] ||
    fail "the conversation has an impossible name: $(printf '%q/%q' "$project" "${d[8]}")"
  [[ -z $session || ${session#-} == "${d[8]}" ]] || fail "$there sent another conversation than was asked for"
  session=${d[8]}
  for i in "${d[@]:11}"; do sizes+=("${i%%$'\t'*}"); ignored+=("${i#*$'\t'}"); done
  for i in "${!with[@]}"; do
    w=${with[i]#"$dir"/}
    w=${w#./}
    with[i]=
    for p in "${ignored[@]}"; do if [[ ${w%/} == "${p%/}" ]]; then with[i]=$p; fi; done
    [[ -n ${with[i]} ]] || usage "$w isn't one of the ignored files of $dir:$(printf '\n  %q' "${ignored[@]}")"
  done

  args=("$dir" "$common" "$ref" "$store" "$project" "$session")
  at "$tgt" probe "${args[@]}" </dev/null >"$tmp/probe" || ended $?
  mapfile -d '' -t p <"$tmp/probe"
  noise "$tgt" "${p[0]-}"
  at "$src" judge "$dir" "$ref" "$head" "$staged" "$work" "$store" "$project" "$session" <"$tmp/probe" >"$tmp/judge" || ended $?
  mapfile -d '' -t j <"$tmp/judge"

  i="on ${ref#refs/heads/}"
  [[ $ref != - ]] || i="at ${head:0:12}"
  echo "worktree      $dir $i, $(plural "${j[1]}" commit) $where doesn't have, $(plural "${d[6]}" 'changed file')"
  [[ -z $session ]] || echo "conversation  $session, last used $(date -d "@${d[10]}" '+%F %R'), ${d[9]}"
  case ${p[1]} in
    absent) echo "There is no repository for it on $where, so it becomes a separate clone." ;;
    linkable) echo "It becomes a worktree of $common on $where." ;;
  esac
  if [[ ${#ignored[@]} -gt 0 ]]; then
    w=
    for i in "${!ignored[@]}"; do w+=$(printf '%3d  %s\t%s' $((i + 1)) "$(shown "${ignored[i]}")" "${sizes[i]}")$'\n'; done
    if [[ -n $asked || ! -t 0 ]]; then
      echo "Ignored by git, so not moved${with[*]:+ but for what --with names}:"
      printf %s "$w"
    else
      echo 'Ignored by git, so not moved unless you say so:'
      printf %s "$w"
      ask
    fi
  fi

  # The same conversation needn't go again.
  [[ ${j[3]} != same ]] || local sent=
  hash=$(sha256sum <"$tmp/probe")
  at "$src" pack "$dir" "$ref" "$head" "$staged" "$work" "$store" "${sent-$project}" "${sent-$session}" "${with[@]}" <"$tmp/probe" |
    at "$tgt" unpack "${hash%% *}" "${args[@]}" || ended $?

  i=moved
  [[ ${j[2]} != same || -n $session && ${j[3]} != same || ${#with[@]} -gt 0 ]] || i="$where has the same already"
  if [[ $tgt == here ]]; then echo "$i. Continue here with:"; else echo "$i. Continue on $there with:"; fi
  if [[ -n $session ]]; then echo "  cd '$dir' && ${resume}claude --resume $session"; else echo "  cd '$dir'"; fi
  if [[ $tgt == here ]]; then
    echo "Leave $there's copy alone until you send the task back: work in both is refused as diverged."
  else
    echo 'Leave this copy alone until you bring the task back: work in both is refused as diverged.'
  fi
}

# noise <side> <the first record of its output>: a shell that prints at login spoils the data.
noise() {
  [[ $2 == task-move ]] ||
    fail "$([[ $1 == here ]] && echo "$here" || echo "$there") printed something before the data. A login shell there prints without a terminal: $(printf %q "${2:0:80}")"
}

[[ -n ${TASK_MOVE_FAR-} ]] || { main "$@"; exit; }
