# What the NixOS tests share about the shell hooks: an interactive shell's raw bytes
# through a pty session, and what they must hold. `run(command, input)` is the test's
# way to start a session and return its output.
import re

# The answers fish waits for from the terminal it asks about itself before it reads input.
FISH_ANSWERS = "\\e[?62c\\e[1;1R\\e]11;rgb:0000/0000/0000\\e\\\\"
# Two commands, the second failing: each prompt and output is marked, and the status follows.
MARKED = r"\x1b\]133;A.*\x1b\]133;B.*\x1b\]133;C.*\x1b\]133;D;0.*\x1b\]133;A.*\x1b\]133;B.*\x1b\]133;C.*\x1b\]133;D;1"
# The directory the shell cds into, and its OSC 7 path: a space and a non-ASCII character, percent-encoded.
DIR = "/tmp/a é"
CWD = r"\x1b\]7;file://[^/\x07\x1b]*/tmp/a%20%C3%A9(\x07|\x1b\\)"
# The character starship's default prompt ends in; the shells' own prompts never print it.
STARSHIP_PROMPT = "❯"


def shell_bytes(run, shell, setup="", env=""):
    """The shell's output as it cds, runs `echo` and `false`, and exits; `setup` runs first.

    `env` is an `env` argument list the shell starts under, such as `-u POCKETNIX_TAB`."""
    answers = FISH_ANSWERS if shell == "fish" else ""
    command = f"env {env} {shell} -i" if env else f"{shell} -i"
    return run(command, f'{answers}{setup}mkdir -p "{DIR}"\\rcd "{DIR}"\\recho hi\\rfalse\\rexit 0\\r')


def reports(out):
    return re.search(MARKED, out, re.S) is not None and re.search(CWD, out) is not None


def silent(out):
    return "\x1b]7;" not in out and "\x1b]133;" not in out
