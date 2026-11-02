# Every constant more than one language shares: plain data, importable without pkgs.
# nix/wire-gen.nix renders it into checked-in generated files (`nix run .#wire`), each
# headed by a do-not-edit line naming this file; Nix consumers and the Python GUI probe
# import it directly. A stale generated file fails `checks.<system>.wire`.
#
# Sections are attrsets of groups. A group is
#   { doc?; targets = ["go" "kotlin" "rust"]; hex?; rust?; kotlinType?; entries = [ ... ]; }
# and an entry is { name; value; doc?; kotlin?; rust?; }. `name` is the Go identifier
# where Go is a target; Kotlin and Rust use it in SCREAMING_SNAKE_CASE unless the entry
# sets `kotlin` or `rust`. `targets` keeps a Kotlin- or GUI-only edit out of the Go
# output, whose every change rebuilds the guest image. Entries keep list order; groups
# render sorted by name.
{
  # The agent wire (go/internal/protocol, the app's agent link).
  agent = {
    streams = {
      doc = "Stream kinds a Hello can open.";
      targets = ["go" "kotlin"];
      entries = [];
    };
    # Control request and push types, and guest-socket request types.
    requests = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    events = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    guestRequests = {
      targets = ["go"];
      entries = [];
    };
    # Feature names of the Hellos' features map, each with the version this tree serves.
    features = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    # Error codes: an entry also carries `legacy`, the message prefix an agent without
    # codes sends, which the app's fallback map matches.
    errors = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    # The port, the protocol versions, frame types and limits.
    versions = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    port = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    frames = {
      targets = ["go" "kotlin"];
      hex = true;
      entries = [];
    };
    limits = {
      targets = ["go" "kotlin"];
      entries = [];
    };
  };

  # The GUI protocol (docs/gui-protocol.md, whose tables a check compares).
  gui = {
    frames = {
      targets = ["kotlin" "rust"];
      hex = true;
      entries = [];
    };
    encodings = {
      targets = ["kotlin" "rust"];
      entries = [];
    };
    helloFlags = {
      targets = ["kotlin" "rust"];
      hex = true;
      entries = [];
    };
    limits = {
      targets = ["kotlin" "rust"];
      entries = [];
    };
  };

  # Sockets, systemd fd names and the frame-buffers request, shared with nix/module.nix.
  paths = {
    sockets = {
      targets = ["go" "rust"];
      entries = [];
    };
    fdNames = {
      targets = ["rust"];
      entries = [];
    };
    frameBuffers = {
      targets = ["go" "rust"];
      entries = [];
    };
  };

  # Release names and the binary cache. A flake's nixConfig must be a literal, so
  # flake.nix and templates/default/flake.nix are checked against `cache`, not generated.
  release = {
    repo = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    assets = {
      targets = ["go" "kotlin"];
      entries = [];
    };
    cache = {
      url = "https://pocketnix.cachix.org";
      key = "pocketnix.cachix.org-1:KklXzNwjpGzopowh99lwsL3IeaidLtH+Fw7wniLw9Nw=";
    };
  };
}
