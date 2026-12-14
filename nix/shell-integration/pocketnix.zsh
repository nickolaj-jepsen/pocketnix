# Reports the working directory (OSC 7) and marks prompts and command output (OSC 133)
# for the pocketnix app. It leaves PROMPT to the user's prompt setup and only appends to it.
# Written against the escape sequences' specifications; Ghostty's own hooks are the model.
[[ -o interactive ]] || return 0
# Only in the app's sessions (the agent sets POCKETNIX_TAB), never on a dumb terminal.
[[ -n ${POCKETNIX_TAB-} && $TERM != dumb ]] || return 0
# Not exported: a child shell loads it afresh.
(( ${+__pocketnix_loaded} )) && return 0
typeset -g __pocketnix_loaded=1 __pocketnix_seen= __pocketnix_status=0

# First among the precmd functions: $? is still the command's.
__pocketnix_save() {
  __pocketnix_status=$?
}

__pocketnix_prompt() {
  local s=$PWD out= c i LC_ALL=C
  for ((i = 1; i <= ${#s}; i++)); do
    c=${s[i]}
    case $c in
      [a-zA-Z0-9/._~-]) out+=$c ;;
      *) out+=$(printf '%%%02X' "'$c") ;;
    esac
  done
  [[ -n $__pocketnix_seen ]] && printf '\e]133;D;%s\a' "$__pocketnix_status"
  __pocketnix_seen=1
  printf '\e]133;A\a\e]7;file://%s%s\a' "${HOST//[[:cntrl:]]/}" "$out"
  # Source this after a prompt framework's precmd functions are registered: one that sets PROMPT in a later one hides the mark.
  [[ $PROMPT == *']133;B'* ]] || PROMPT+=$'%{\e]133;B\a%}'
}

__pocketnix_preexec() {
  printf '\e]133;C\a'
}

precmd_functions=(__pocketnix_save $precmd_functions __pocketnix_prompt)
preexec_functions+=(__pocketnix_preexec)
