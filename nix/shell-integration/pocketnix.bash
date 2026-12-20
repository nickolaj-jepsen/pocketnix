# Reports the working directory (OSC 7) and marks prompts and command output (OSC 133)
# for the pocketnix app. It leaves PS1 to the user's prompt setup and only appends to it.
# Written against the escape sequences' specifications; Ghostty's own hooks are the model.
[[ $- == *i* ]] || return 0
# Only in the app's sessions (the agent sets POCKETNIX_TAB), never on a dumb terminal.
[[ -n ${POCKETNIX_TAB-} && $TERM != dumb ]] || return 0
# Not exported: a child shell loads it afresh.
[[ -n ${__pocketnix_loaded-} ]] && return 0
(( BASH_VERSINFO[0] > 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] >= 4) )) || return 0
__pocketnix_loaded=1
__pocketnix_seen=

# Keeps $?, which the prompt command entries between this and __pocketnix_prompt must still see.
__pocketnix_save() {
  __pocketnix_status=$1
  return "$1"
}

__pocketnix_prompt() {
  local s=$PWD out="" c i LC_ALL=C
  for ((i = 0; i < ${#s}; i++)); do
    c=${s:i:1}
    case $c in
      [a-zA-Z0-9/._~-]) out+=$c ;;
      *)
        printf -v c '%%%02X' "'$c"
        out+=$c
        ;;
    esac
  done
  [[ -n $__pocketnix_seen ]] && printf '\e]133;D;%s\a' "$__pocketnix_status"
  __pocketnix_seen=1
  printf '\e]133;A\a\e]7;file://%s%s\a' "${HOSTNAME//[[:cntrl:]]/}" "$out"
  # Source this after a prompt framework's init: one that sets PS1 later hides the mark.
  [[ $PS1 == *'133;B'* ]] || PS1+='\[\e]133;B\a\]'
}

[[ $PS0 == *'133;C'* ]] || PS0+='\e]133;C\a'
if [[ $(declare -p PROMPT_COMMAND 2>/dev/null) == 'declare -a'* ]]; then
  PROMPT_COMMAND=('__pocketnix_save $?' "${PROMPT_COMMAND[@]}" __pocketnix_prompt)
else
  # Joined by newlines: a prompt command may end in `;` or `&` already.
  # Bash accepts PROMPT_COMMAND as either a string or an array; preserve the string fallback.
  # shellcheck disable=SC2178,SC2128
  PROMPT_COMMAND='__pocketnix_save $?'$'\n'${PROMPT_COMMAND:+$PROMPT_COMMAND$'\n'}'__pocketnix_prompt'
fi
