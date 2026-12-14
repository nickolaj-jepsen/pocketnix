# Reports the working directory (OSC 7) and marks prompts and command output (OSC 133)
# for the pocketnix app, for a fish that doesn't do so itself (before 4.0). It wraps the
# user's fish_prompt rather than replacing it.
# Written against the escape sequences' specifications; Ghostty's own hooks are the model.
# Only in the app's sessions (the agent sets POCKETNIX_TAB), never on a dumb terminal.
if status is-interactive; and set -q POCKETNIX_TAB; and test "$TERM" != dumb; and not set -q __pocketnix_loaded; and test (string match -r '^\d+' -- $version) -lt 4
    set -g __pocketnix_loaded 1

    function __pocketnix_wrap --on-event fish_prompt
        # Once, on the first prompt: by then the user's config has defined fish_prompt.
        functions -e __pocketnix_wrap
        functions -c fish_prompt __pocketnix_user_prompt
        function fish_prompt
            __pocketnix_user_prompt $argv
            printf '\e]133;B\a'
        end
    end

    function __pocketnix_prompt --on-event fish_prompt
        printf '\e]133;A\a'
        printf '\e]7;file://%s%s\a' $hostname (string escape --style=url -- $PWD)
    end

    function __pocketnix_preexec --on-event fish_preexec
        printf '\e]133;C\a'
    end

    function __pocketnix_postexec --on-event fish_postexec
        printf '\e]133;D;%s\a' $status
    end
end
