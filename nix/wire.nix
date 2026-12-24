# Every constant more than one language shares: plain data, importable without pkgs.
# nix/wire-gen.nix renders it into checked-in generated files (`nix run .#wire`), each
# headed by a do-not-edit line naming this file; Nix consumers and the Python GUI probe
# import it directly. A stale generated file fails `checks.<system>.wire`.
#
# Sections are attrsets of groups. A group is
#   { doc?; targets = ["go" "kotlin" "rust"]; hex?; goType?; kotlinType?; rustType?; legacyMap?; list?; entries = [ ... ]; }
# and an entry is { name; value or bit; doc?; targets?; kotlin?; rust?; kotlinType?; rustType?; legacy?; }.
# A group with `list = { go; kotlin; }` renders as one Go string slice and one Kotlin enum
# of those names, its entries being the enum's: the app's `when` over one is then exhaustive.
# `name` is the Go identifier where Go is a target; Kotlin and Rust use it in
# SCREAMING_SNAKE_CASE unless the entry sets `kotlin` or `rust`. A group's `goType`,
# `kotlinType` and `rustType` type its numbers in that language (Go leaves them untyped
# otherwise; Rust needs one), and an entry's override its group's. A `bit` entry is
# 1 shifted left by it. `doc` is language-neutral prose, without the constant's own
# name: the renderer wraps it for Go and Rust and puts it on one KDoc line for Kotlin.
# `targets` keeps a Kotlin- or GUI-only edit out of the Go output, whose every change
# rebuilds the guest image; an entry's narrow its group's. Entries keep list order;
# groups render sorted by name. `release.cache`, `release.flake`, `paths.hostState` and `paths.remote` are
# plain data for Nix consumers and checks, not groups; other Nix consumers read a group through `values`.
let
  # The compositor's default; the agent's MaxFrameBuffers follows from it.
  framesInFlight = 3;

  # The Hellos' features map: one feature per area of stream kinds and requests, each with
  # the version this tree serves. `features` renders the names, `featureVersions` the versions.
  features = [
    {
      name = "FeatureTerminal";
      value = "terminal";
      version = 2;
      doc = "Terminal tabs: the pty and font streams.";
    }
    {
      name = "FeatureForward";
      value = "forward";
      version = 1;
      doc = "Port forwards to the guest's loopback: the forward and udp streams.";
    }
    {
      name = "FeatureGUI";
      value = "gui";
      version = 1;
      doc = "Guest windows: the gui stream.";
    }
    {
      name = "FeatureVideo";
      value = "video";
      version = 1;
      doc = "The whole guest desktop as video: the video stream. Served when `gui.backends` has it.";
    }
    {
      name = "FeatureAudio";
      value = "audio";
      version = 1;
      doc = "The guest's sound: the audio stream.";
    }
    {
      name = "FeatureFiles";
      value = "files";
      version = 1;
      doc = ''
        The guest's files: the file provider's file stream, and the share and save
        streams that carry shared, picked, copied and saved bytes.
      '';
    }
    {
      name = "FeatureHostFS";
      value = "hostfs";
      version = 1;
      doc = "Android folders shared into the guest: the hostfs stream.";
    }
    {
      name = "FeatureControl";
      value = "control";
      version = 1;
      doc = "The control stream itself: its config, ping and power requests.";
    }
    {
      name = "FeatureManaged";
      value = "managed";
      version = 1;
      doc = ''
        The managed guest's updates, generations, packages and storage: their control
        requests and the updates state.
      '';
    }
    {
      name = "FeatureHost";
      value = "host";
      version = 1;
      doc = "The phone's state in the guest, and the guest's wake locks on the phone.";
    }
    {
      name = "FeatureNotify";
      value = "notify";
      version = 2;
      doc = "Guest notifications and questions on Android, and their actions back in the guest.";
    }
    {
      name = "FeatureClipboard";
      value = "clipboard";
      version = 1;
      doc = "The clipboard shared between Android and the guest, text and typed.";
    }
    {
      name = "FeatureWatch";
      value = "watch";
      version = 1;
      doc = "A light link to a guest the app isn't on: the watch stream.";
    }
    {
      name = "FeatureJobs";
      value = "jobs";
      version = 1;
      doc = "Jobs the phone boots the guest for: the config's jobs, and running one.";
    }
  ];
in rec {
  # A group's entries by name, as Nix consumers read them.
  values = group: builtins.listToAttrs (map (e: {inherit (e) name value;}) group.entries);

  # The agent wire (go/internal/protocol, the app's agent link). Struct fields stay
  # there, hand-written; protocol.go's package doc says what each stream carries.
  agent = {
    remoteSockets = {
      targets = ["kotlin"];
      entries = [
        {
          name = "RemoteAgentSocket";
          value = "pocketnix/agent.sock";
          doc = "A remote agent's socket, relative to its user's XDG_RUNTIME_DIR.";
        }
      ];
    };
    streams = {
      doc = "Stream kinds a Hello can open.";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "StreamControl";
          value = "control";
        }
        {
          name = "StreamPTY";
          value = "pty";
        }
        {
          name = "StreamForward";
          value = "forward";
        }
        {
          name = "StreamUDP";
          value = "udp";
          doc = ''
            A stream kind of its own, not a forward option, so an agent without it
            refuses rather than splicing datagrams into TCP.
          '';
        }
        {
          name = "StreamFont";
          value = "font";
        }
        {
          name = "StreamAudio";
          value = "audio";
          doc = ''
            Carries the guest's sound to the app after the Hello: raw PCM, signed
            16-bit little-endian, 48 kHz, 2 channels interleaved, as it plays.
            Nothing comes while the guest is silent. A newer audio stream ends the
            older one.
          '';
        }
        {
          name = "StreamGUI";
          value = "gui";
          doc = ''
            Handed to the guest compositor over its GUI socket; the compositor answers the
            Hello. The agent refuses it unless the wayland backend is installed.
          '';
        }
        {
          name = "StreamVideo";
          value = "video";
          doc = "The whole guest desktop as H.264, handed to the video bridge (docs/video-protocol.md).";
        }
        {
          name = "StreamShare";
          value = "share";
          doc = ''
            Carries one shared file: Hello.Name and Hello.Size, then Size bytes; the
            agent answers [Done] with where it went. With Hello.Ref it carries bytes
            the other way, answering a pick or a clipboard request instead of being
            a share.
          '';
        }
        {
          name = "StreamFile";
          value = "file";
          doc = "One file-provider operation, Hello.Op on Hello.Path.";
        }
        {
          name = "StreamSave";
          value = "save";
          doc = ''
            Carries a transfer's bytes to the app: Hello.Ref names it, and the
            agent's Hello (Name, Size) comes once the bytes are there, then the
            bytes; the app answers [Done] once it stored them, or an [Error].
          '';
        }
        {
          name = "StreamHostFS";
          value = "hostfs";
          doc = ''
            Carries one shared Android folder's file operations, Hello.Name naming
            the folder. The roles flip after the Hellos: the agent sends
            HostFSRequest frames and the app answers each with a HostFSReply frame
            carrying its ID, in any order. The app keeps a few open per folder;
            while it has none, the mount's operations fail with EIO.
          '';
        }
        {
          name = "StreamWatch";
          value = "watch";
          doc = ''
            A control stream for an app on another guest: notifications and their
            answers, and the sessions request. It doesn't count as a connected app. A
            kind of its own, so an older agent refuses it rather than sending everything.
          '';
        }
      ];
    };

    requests = {
      doc = ''
        Messages the app sends: the Hello that opens every stream, and the
        control stream's requests ([Request]), each answered in order by a
        message of its own type or an [Error].
      '';
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "TypeHello";
          value = "hello";
          doc = "Opens every stream, and is the agent's answer to it.";
        }
        {
          name = "TypePing";
          value = "ping";
          doc = "Answered by pong.";
        }
        {
          name = "TypePoweroff";
          value = "poweroff";
        }
        {
          name = "TypeReboot";
          value = "reboot";
        }
        {
          name = "TypeUpdateCheck";
          value = "update-check";
          doc = "Looks for a newer system now.";
        }
        {
          name = "TypeUpdateApply";
          value = "update-apply";
          doc = ''
            Fetches and switches to the newest system, checking first when no check
            has found one.
          '';
        }
        {
          name = "TypeSwitchGeneration";
          value = "switch-generation";
          doc = ''
            Switches to [Request.Generation]: a rollback, or forward again. It
            cancels a running check or download first.
          '';
        }
        {
          name = "TypeUpdateCancel";
          value = "update-cancel";
          doc = "Stops a running check or download.";
        }
        {
          name = "TypeHistory";
          value = "history";
          doc = "Asks for the user's shell history, answered with [History].";
        }
        {
          name = "TypeSessions";
          value = "sessions";
          doc = "Asks for the live terminal sessions a reattach can take, answered with [Sessions].";
        }
        {
          name = "TypeSelections";
          value = "selections";
          doc = ''
            Writes a managed guest's [Selections] for its next rebuild, and is
            answered with them.
          '';
        }
        {
          name = "TypePackageAdd";
          value = "package-add";
          doc = ''
            Adds [Request.Packages] (nixpkgs attributes) to a managed guest's user
            profile.
          '';
        }
        {
          name = "TypePackageRemove";
          value = "package-remove";
          doc = "Removes [Request.Packages] from a managed guest's user profile.";
        }
        {
          name = "TypeRun";
          value = "run";
          doc = ''
            Fetches [Request.Package] to run it once; its outcome arrives as
            [Updates.Run].
          '';
        }
        {
          name = "TypeStorage";
          value = "storage";
          doc = "Asks for the guest's root filesystem's [Storage].";
        }
        {
          name = "TypeReclaim";
          value = "reclaim";
          doc = ''
            Prunes old generations, collects garbage, hard-links the store's
            identical files and trims, as an [UpdateCleaning] operation.
          '';
        }
        {
          name = "TypeHostState";
          value = "host-state";
          doc = ''
            Carries [Request.Host]: on connect, and when the phone's state changes.
            Agents older than this answer an Error.
          '';
        }
        {
          name = "TypeHostFolders";
          value = "host-folders";
          doc = ''
            Replaces the set of mounted Android folders ([Request.Folders]): new
            names are mounted, missing ones unmounted. Answered by its own type, or
            an Error naming the folders that couldn't be mounted (the rest are).
          '';
        }
        {
          name = "TypeSetClipboard";
          value = "set-clipboard";
          doc = "Hands the agent Android's clipboard, which a guest paste returns.";
        }
        {
          name = "TypeShareText";
          value = "share-text";
          doc = "Delivers shared text to the share directory or command.";
        }
        {
          name = "TypeResolvePath";
          value = "resolve-path";
          doc = ''
            Asks which file-provider document the absolute guest Path is (a
            terminal's file:// link). The answer is a [Done] of this type whose
            Path is relative to files.root ("" for the root itself), or an error
            when the path, symlinks resolved, is outside it.
          '';
        }
        {
          name = "TypeNotifyAction";
          value = "notify-action";
          doc = ''
            Reports that the user chose Request.Key on Request.Notification; the app
            has removed the notification.
          '';
        }
        {
          name = "TypeNotifyClosed";
          value = "notify-closed";
          doc = ''
            Reports that notification Request.Notification went away with
            Request.Reason (a Closed* value).
          '';
        }
        {
          name = "TypeGuestDone";
          value = "guest-done";
          doc = ''
            Ends the transfer Ref: Request.Cancelled when the user backed out,
            Request.Error when it failed, otherwise done (a pick, after its files).
          '';
        }
        {
          name = "TypeJobRun";
          value = "job-run";
          doc = ''
            Runs the config's job Request.Job as the run Request.Ref, answered once
            accepted; what becomes of it arrives as [JobState]. With the current or
            last run's Ref it starts nothing and has that run's state pushed again. The
            push may come before the answer. Refused with not-found, busy (another run
            is under way), disabled (this agent runs no units) or invalid.
          '';
        }
        {
          name = "TypeJobStop";
          value = "job-stop";
          doc = ''
            Stops the run Request.Ref, whose end arrives as a [JobState]. A ref that
            isn't under way is no error.
          '';
        }
      ];
    };
    events = {
      doc = ''
        Messages the agent sends: replies, and pushes on the control stream
        ([Event] unless named otherwise). A push never has a top-level "id".
      '';
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "TypeError";
          value = "error";
          doc = "Answers a Hello or a request that failed ([Error]).";
        }
        {
          name = "TypePong";
          value = "pong";
        }
        {
          name = "TypeConfig";
          value = "config";
          doc = "The module's [Config], on connect and on every change.";
        }
        {
          name = "TypeUpdates";
          value = "updates";
          doc = ''
            The push of [Updates], and the app's request for a fresh one (a
            desktop's `switch` changes generations under the app).
          '';
        }
        {
          name = "TypeWake";
          value = "wake";
          doc = "The push of [Wake], on connect and on every change.";
        }
        {
          name = "TypePortListeners";
          value = "port-listeners";
          doc = ''
            The push of [PortListeners], on connect and whenever the set changes.
            While the module's forwardOffers is off the set is empty, so turning it
            off withdraws the offers.
          '';
        }
        {
          name = "TypeNotify";
          value = "notify";
          doc = "Posts an Android notification (Title, Body).";
        }
        {
          name = "TypeNotifyClose";
          value = "notify-close";
          doc = "Withdraws notification Event.Notification.";
        }
        {
          name = "TypeAsks";
          value = "asks";
          doc = ''
            The push of [Asks]: on connect, to an app that serves the notify feature
            at [NotifyAskVersion], and whenever the set changes. A watch stream gets it too.
          '';
        }
        {
          name = "TypeOpen";
          value = "open";
          doc = "Opens URL on Android, or Path: a file under the file provider's root.";
        }
        {
          name = "TypeGuestClipboard";
          value = "guest-clipboard";
          doc = "Sets Android's clipboard to Text.";
        }
        {
          name = "TypeShare";
          value = "share";
          doc = ''
            Offers Paths (relative to the file provider's root) or Text through
            Android's share sheet.
          '';
        }
        {
          name = "TypePick";
          value = "pick";
          doc = ''
            Shows Android's document picker (Types, Multiple). The app sends each
            picked file on a share stream with Ref, then guest-done.
          '';
        }
        {
          name = "TypeSave";
          value = "save";
          doc = ''
            Asks where to store Name (MIME, Size; 0 when deferred) on Android. The
            app fetches it on a save stream with Ref, or answers guest-done
            Cancelled.
          '';
        }
        {
          name = "TypeGuestClipboardData";
          value = "guest-clipboard-data";
          doc = ''
            Puts a guest copy of MIME (Size bytes) on Android's clipboard; the app
            fetches it on a save stream with Ref. Older apps ignore it, where a
            guest-clipboard would clear the clipboard.
          '';
        }
        {
          name = "TypeClipboardRequest";
          value = "clipboard-request";
          doc = ''
            Asks for the clipboard's data of MIME, which the app sends on a share
            stream with Ref, or answers guest-done with Error.
          '';
        }
        {
          name = "TypeDone";
          value = "done";
          doc = "Ends a share or file-write stream ([Done]).";
        }
        {
          name = "TypeJobState";
          value = "job-state";
          doc = ''
            The push of a run's [JobState], to control streams only: as it starts, as it
            ends, and when a job-run names it again. The same state may come twice.
          '';
        }
      ];
    };
    guestRequests = {
      doc = ''
        Requests on the agent's guest-local unix socket ([GuestSocket]): one
        JSON line each way per request, as many as the connection likes. The
        agent answers with [GuestReply].
      '';
      targets = ["go"];
      entries = [
        {
          name = "GuestNotify";
          value = "notify";
          doc = ''
            Posts a notification (Title, Body, and the notification fields),
            answered with its id ([GuestReply].ID), which the agent assigns.
          '';
        }
        {
          name = "GuestNotifyClose";
          value = "notify-close";
          doc = ''
            Withdraws notification ID (CloseNotification, or an expiry); the app
            gets a notify-close event.
          '';
        }
        {
          name = "GuestAsk";
          value = "ask";
          doc = ''
            Posts a question (Title, Body, AppName, Actions as its choices, Ref) and
            is answered when the user chooses: [GuestReply].Text is the choice's key,
            or Cancelled. Hanging up withdraws it.
          '';
        }
        {
          name = "GuestAskCancel";
          value = "ask-cancel";
          doc = ''
            Ends, as cancelled, every open question whose Ref is Ref or starts with
            Ref + "/". None open is no error.
          '';
        }
        {
          name = "GuestSubscribe";
          value = "subscribe";
          doc = ''
            Answered once, then the connection carries [GuestEvent] lines until
            either side closes it. No idle deadline applies.
          '';
        }
        {
          name = "GuestOpen";
          value = "open";
          doc = "Opens URL, or Path (absolute in the guest), on Android.";
        }
        {
          name = "GuestCopy";
          value = "copy";
          doc = "Copies Text to Android's clipboard.";
        }
        {
          name = "GuestPaste";
          value = "paste";
          doc = "Answers Android's clipboard as Text.";
        }
        {
          name = "GuestSubscribeClipboard";
          value = "subscribe-clipboard";
          doc = ''
            Answered once, then the connection carries a [ClipboardEvent] line for
            the clipboard as it is (when it holds anything) and one for each change
            after it, until either side closes it. A reader that falls behind gets
            only the latest change. No idle deadline applies.
          '';
        }
        {
          name = "TypeClipboard";
          value = "clipboard";
          doc = "A [ClipboardEvent]'s type.";
        }
        {
          name = "GuestShare";
          value = "share";
          doc = ''
            Offers Paths (absolute, under the file provider's root) or Text to
            Android's share sheet. It doesn't wait for the user.
          '';
        }
        {
          name = "GuestPick";
          value = "pick";
          doc = ''
            Asks the user for files on Android (Types: MIME types such as image/*,
            Multiple). They land in the share directory, and the answer's Paths
            name them; Cancelled when the user backed out.
          '';
        }
        {
          name = "GuestSave";
          value = "save";
          doc = ''
            Stores the attached file on Android where the user picks, as Name
            (MIME); answered once stored, or Cancelled. With nothing attached it is
            answered (Ref) once the user picked, and save-data brings the bytes.
          '';
        }
        {
          name = "GuestSaveData";
          value = "save-data";
          doc = "Supplies the attached file to the deferred save Ref; answered once stored.";
        }
        {
          name = "GuestClipboardTypes";
          value = "clipboard-types";
          doc = "Answers the clipboard's MIME types in Types.";
        }
        {
          name = "GuestHost";
          value = "host";
          doc = "Answers the agent's current [HostState] as JSON text.";
        }
      ];
    };
    features = {
      doc = ''
        Feature names, the keys of a Hello's features map. A peer that sends the map
        serves only the features in it.
      '';
      targets = ["go" "kotlin"];
      entries = map (f: removeAttrs f ["version"]) features;
    };
    featureVersions = {
      doc = ''
        The version of each feature this tree serves, the values of a Hello's features
        map. A change to a feature that a peer must know of bumps its version.
      '';
      targets = ["go" "kotlin"];
      goMapFunc = {
        name = "Features";
        doc = ''
          Features is the features map of a peer that serves every feature this tree
          defines, each at the version it defines. Every call returns a new map.
        '';
      };
      entries =
        map (f: {
          name = "${f.name}Version";
          value = f.version;
        })
        features;
    };
    # Error codes, stable tokens never reworded. An entry may also carry `legacy`, the
    # message prefixes with which an agent without codes means it: Kotlin gets them as
    # the group's `legacyMap`, the app's fallback. A new code arrives with its first
    # emitter.
    errors = {
      doc = ''
        Error codes, in [Error].Code and [GuestReply].Code: stable tokens that
        receivers match instead of the message.
      '';
      targets = ["go" "kotlin" "rust"];
      legacyMap = "LEGACY_CODES";
      entries = [
        {
          name = "CodeUnknownRequest";
          value = "unknown-request";
          legacy = ["unknown request"];
        }
        {
          name = "CodeUnknownStream";
          value = "unknown-stream";
          legacy = ["unknown stream"];
        }
        {
          name = "CodeUnknownOp";
          value = "unknown-op";
          legacy = ["unknown file operation"];
        }
        {
          name = "CodeDisabled";
          value = "disabled";
          legacy = ["GUI is not enabled" "audio is not enabled"];
        }
        {
          name = "CodeUnavailable";
          value = "unavailable";
        }
        {
          name = "CodeNotFound";
          value = "not-found";
        }
        {
          name = "CodeInvalid";
          value = "invalid";
        }
        {
          name = "CodeDenied";
          value = "denied";
        }
        {
          name = "CodeNeedsBuilds";
          value = "needs-builds";
        }
        {
          name = "CodeBusy";
          value = "busy";
        }
      ];
    };
    terminal = {
      doc = "Terminal sessions.";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "TerminalReattachVersion";
          value = 2;
          doc = ''
            The terminal feature's version from which a session outlives a dropped
            pty stream: the agent keeps its recent output, and a pty Hello naming
            its tab and the bytes read reattaches it.
          '';
        }
        {
          name = "MaxSessions";
          value = 32;
          doc = ''
            How many sessions one agent keeps, detached and exited-but-kept ones
            included, and so the most tabs the app opens for the sessions it lists.
          '';
        }
      ];
    };
    notifications = {
      doc = "Questions: notifications the guest waits on ([Asks]).";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "NotifyAskVersion";
          value = 2;
          doc = "The notify version with questions: the asks push, and [NotifyAction].Auth.";
        }
        {
          name = "MaxAskChoices";
          value = 3;
          doc = "Caps a question's choices: Android shows no more buttons.";
        }
      ];
    };
    jobConditions = {
      doc = "What must hold on the phone before it starts a [Job].";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "JobCharging";
          value = "charging";
        }
        {
          name = "JobUnmetered";
          value = "unmetered";
        }
      ];
    };
    jobPhases = {
      doc = "[JobState.Phase]: all but the first are final.";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "JobRunning";
          value = "running";
        }
        {
          name = "JobDone";
          value = "done";
        }
        {
          name = "JobFailed";
          value = "failed";
          doc = "The unit failed, couldn't start, or was skipped by a condition of its own.";
        }
        {
          name = "JobOverrun";
          value = "overrun";
          doc = "The agent stopped the unit at [Job.LimitSeconds].";
        }
        {
          name = "JobStopped";
          value = "stopped";
          doc = "A job-stop ended it.";
        }
      ];
    };
    jobLimits = {
      doc = "Limits of jobs.";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "MinJobIntervalSeconds";
          value = 900;
          doc = "The least [Job.IntervalSeconds]: a shorter one counts as this.";
        }
        {
          name = "JobLogLines";
          value = 20;
          doc = "The most lines in [JobState.Log].";
        }
        {
          name = "JobLogLineBytes";
          value = 500;
          doc = "The most bytes in a line of [JobState.Log].";
        }
      ];
    };
    # Nix's builtins.match, Go's regexp and Kotlin's Regex read them: the doubled backslash in the
    # unit's brackets is one to each.
    jobNames = {
      doc = "Names in a job's config, as regular expressions over the whole name.";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "JobNamePattern";
          value = "[A-Za-z0-9_-]+";
        }
        {
          name = "JobUnitPattern";
          value = "[A-Za-z0-9:_.@\\\\-]+\\.service";
          targets = ["go"];
          doc = "A systemd service, and neither a glob nor a path, which systemctl would expand.";
        }
      ];
    };
    versions = {
      doc = ''
        Protocol versions. Version is bumped on any incompatible change.
        Additive changes (new optional fields, new message types, which
        receivers ignore when unknown) keep it. A side speaks every version from
        MinVersion to Version: the app's Hello sends its range, the agent answers
        with the highest version both speak (see [Negotiate]), so a newer app can
        still reach an older guest, say to update it.
      '';
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "Version";
          value = 1;
        }
        {
          name = "MinVersion";
          value = 1;
        }
      ];
    };
    services = {
      doc = ''
        The switches of [Selections], the options of the module's
        pocketnix.guest.managed.selections.services.
      '';
      targets = ["go" "kotlin"];
      list = {
        go = "Services";
        kotlin = "ServiceId";
      };
      entries = [
        {
          name = "SSH";
          value = "ssh";
        }
        {
          name = "TAILSCALE";
          value = "tailscale";
        }
        {
          name = "PODMAN";
          value = "podman";
        }
        {
          name = "GUI";
          value = "gui";
        }
      ];
    };
    selections = {
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "UserNamePattern";
          value = "[a-z_][a-z0-9_-]{0,31}";
          doc = ''
            A managed guest's user, as a regular expression over the whole name. Go's
            regexp, Kotlin's Regex and Nix's POSIX builtins.match all read it, so it stays
            within what they share.
          '';
        }
      ];
    };
    # Plain ERE, for Nix's builtins.match too. A top-level alternation: anchoring it takes a group.
    theme = {
      targets = ["kotlin"];
      entries = [
        {
          name = "COLOR_KEY";
          value = "foreground|background|cursor|color([0-9]|[1-9][0-9]|1[0-9][0-9]|2[0-4][0-9]|25[0-5])";
          doc = "The theme colors' keys, as a regular expression over the whole key; the app's theme drops any other.";
        }
      ];
    };
    # StreamAudio's doc gives it in prose, and the app's AudioTrackOutput in Android's constants.
    audio = {
      doc = "The audio stream's PCM.";
      targets = ["kotlin"];
      entries = [
        {
          name = "AUDIO_FORMAT";
          value = "S16LE";
        }
        {
          name = "AUDIO_RATE";
          value = 48000;
        }
        {
          name = "AUDIO_CHANNELS";
          value = 2;
        }
      ];
    };
    port = {
      targets = ["go" "kotlin"];
      kotlinType = "Long";
      entries = [
        {
          name = "ControlPort";
          value = 9100;
          doc = "The vsock port the agent listens on for every stream.";
        }
      ];
    };
    frames = {
      doc = ''
        Frame types of [WriteFrame]'s [type u8][length u32 BE][payload]: on pty
        streams, on file streams opened with FileOpen, and on hostfs streams.
      '';
      targets = ["go" "kotlin"];
      hex = true;
      goType = "byte";
      entries = [
        {
          name = "FrameData";
          value = 0;
          doc = "Terminal bytes: keyboard input from the app, output from the guest.";
        }
        {
          name = "FrameResize";
          value = 1;
          doc = "App to agent: [rows u16][cols u16][xpixel u16][ypixel u16].";
        }
        {
          name = "FrameExit";
          value = 2;
          doc = ''
            Agent to app: [status i32], the exit code, or minus the signal number
            that killed the process. The agent closes after it.
          '';
        }
        {
          name = "FrameClose";
          value = 3;
          doc = ''
            App to agent, no payload: the user closed the tab, so the agent hangs the
            session up. From an app serving TerminalReattachVersion, a pty stream that
            ends without it is a lost link, and the session runs on, detached.
          '';
        }
        {
          name = "FileFrameRead";
          value = 16;
          doc = ''
            [offset u64][length u32]; the answer's payload is up to length bytes,
            fewer only at the end of the file.
          '';
        }
        {
          name = "FileFrameWrite";
          value = 17;
          doc = "[offset u64] and the bytes to write there.";
        }
        {
          name = "FileFrameSync";
          value = 18;
          doc = "Flushes the writes so far to disk.";
        }
        {
          name = "FileFrameCommit";
          value = 19;
          doc = ''
            Puts the written file in place of Path, keeping an existing file's mode
            and owner; it ends the stream.
          '';
        }
        {
          name = "FileFrameOK";
          value = 32;
          doc = "Answers a request; a read's carries the bytes.";
        }
        {
          name = "FileFrameError";
          value = 33;
          doc = "Carries a message; the agent closes after it.";
        }
        {
          name = "FrameHostFSRequest";
          value = 48;
          doc = ''
            The agent's: a HostFSRequest, and a write's bytes, as [id u32][header
            length u32][JSON header][data].
          '';
        }
        {
          name = "FrameHostFSReply";
          value = 49;
          doc = "The app's: a HostFSReply, and a read's bytes, laid out as a request is.";
        }
      ];
    };
    limits = {
      doc = "Limits both sides keep to.";
      targets = ["go" "kotlin"];
      entries = [
        {
          name = "MaxLine";
          value = 1024 * 1024;
          doc = "Bounds one JSON line.";
        }
        {
          name = "MaxFramePayload";
          value = 1024 * 1024;
          doc = ''
            Bounds a frame so a corrupt length can't make a reader allocate without
            limit.
          '';
        }
        {
          name = "MaxDatagram";
          value = 65507;
          doc = ''
            The largest payload a UDP stream carries (an IPv4 UDP datagram's
            maximum).
          '';
        }
        {
          name = "MaxHostFSData";
          value = 512 * 1024;
          doc = "Bounds a hostfs frame's data: a FUSE read or write is at most this.";
        }
        {
          name = "MaxPortListeners";
          value = 32;
          doc = ''
            Caps [PortListeners.Ports], whose lowest ports the agent keeps: each
            port is a notification and a bind probe on the phone.
          '';
        }
      ];
    };
  };

  # The GUI protocol (docs/gui-protocol.md, the wire spec). Its names are already
  # SCREAMING_SNAKE_CASE, the same in Kotlin, Rust and nix/gui-test.nix's probe.
  gui = {
    versions = {
      doc = "Protocol versions, negotiated by the hello (docs/gui-protocol.md \"Handshake\").";
      targets = ["kotlin" "rust"];
      rustType = "u32";
      entries = [
        {
          name = "VERSION";
          value = 2;
        }
        {
          name = "MIN_VERSION";
          value = 2;
        }
      ];
    };
    # `direction` is the table's third column; checks.wire compares the rows.
    frames = {
      doc = "Frame types, docs/gui-protocol.md \"Frame types\".";
      targets = ["kotlin" "rust"];
      hex = true;
      rustType = "u8";
      entries = [
        {
          name = "JSON";
          value = 0;
          direction = "both";
        }
        {
          name = "COMMIT";
          value = 1;
          direction = "compositor → app";
        }
        {
          name = "COMMIT_DATA";
          value = 2;
          direction = "compositor → app";
        }
        {
          name = "ICON";
          value = 3;
          direction = "compositor → app";
        }
        {
          name = "PRESENTED";
          value = 16;
          direction = "app → compositor";
        }
        {
          name = "RELEASED";
          value = 17;
          direction = "app → compositor";
        }
        {
          name = "POINTER_MOTION";
          value = 32;
          direction = "app → compositor";
        }
        {
          name = "POINTER_BUTTON";
          value = 33;
          direction = "app → compositor";
        }
        {
          name = "POINTER_AXIS";
          value = 34;
          direction = "app → compositor";
        }
        {
          name = "POINTER_LEAVE";
          value = 35;
          direction = "app → compositor";
        }
        {
          name = "KEY";
          value = 48;
          direction = "app → compositor";
        }
        {
          name = "MODIFIERS";
          value = 49;
          direction = "app → compositor";
        }
        {
          name = "TOUCH_DOWN";
          value = 64;
          direction = "app → compositor";
        }
        {
          name = "TOUCH_UP";
          value = 65;
          direction = "app → compositor";
        }
        {
          name = "TOUCH_MOTION";
          value = 66;
          direction = "app → compositor";
        }
        {
          name = "TOUCH_CANCEL";
          value = 67;
          direction = "app → compositor";
        }
        {
          name = "TOUCH_FRAME";
          value = 68;
          direction = "app → compositor";
        }
      ];
    };
    flags = {
      doc = "A COMMIT's flags.";
      targets = ["kotlin" "rust"];
      rustType = "u16";
      entries = [
        {
          name = "FLAG_BUFFER";
          bit = 0;
        }
        {
          name = "FLAG_FULL";
          bit = 1;
        }
        {
          name = "FLAG_SCROLL";
          bit = 2;
        }
        {
          name = "FLAG_HASH";
          bit = 3;
        }
        {
          name = "FLAG_GROUPED";
          bit = 4;
        }
        {
          name = "FLAG_HIDDEN";
          bit = 5;
        }
      ];
    };
    formats = {
      doc = "A COMMIT's pixel formats.";
      targets = ["kotlin" "rust"];
      rustType = "u8";
      entries = [
        {
          name = "FORMAT_RGBA8888";
          value = 1;
        }
        {
          name = "FORMAT_RGBX8888";
          value = 2;
        }
      ];
    };
    # An unknown encoding is fatal to the app, so a new one needs a hello flag first.
    encodings = {
      doc = "A COMMIT's data encodings.";
      targets = ["kotlin" "rust"];
      rustType = "u8";
      entries = [
        {
          name = "ENCODING_RAW";
          value = 0;
        }
        {
          name = "ENCODING_ZSTD";
          value = 1;
        }
        {
          name = "ENCODING_PAGES";
          value = 2;
          doc = "Guest-physical page addresses: only to an app whose hello said guestRam.";
        }
        {
          name = "ENCODING_VIDEO";
          value = 3;
          doc = "An H.264 access unit: only to an app whose hello said videoCodecs.";
        }
      ];
    };
    limits = {
      doc = "Limits both sides keep to.";
      targets = ["kotlin" "rust"];
      rustType = "usize";
      entries = [
        {
          name = "MAX_FRAME_PAYLOAD";
          inherit (builtins.head (builtins.filter (e: e.name == "MaxFramePayload") agent.limits.entries)) value;
          # The app's agent link has its own: it frames every stream alike.
          targets = ["rust"];
          doc = "Bounds a frame's payload: the agent's MaxFramePayload, since the stream is framed like a pty stream.";
        }
        {
          name = "COMMIT_HEADER_SIZE";
          value = 88;
          doc = "A version 2 COMMIT's headerSize, where its rects start.";
        }
        {
          name = "MAX_RECTS";
          value = 4096;
          doc = "A COMMIT's most rects; the compositor merges beyond that.";
        }
        {
          name = "MAX_DIMENSION";
          value = 16384;
          rustType = "u32";
          doc = "A buffer's largest side, in pixels; the compositor refuses bigger buffers.";
        }
        {
          name = "MAX_BUFFER_BYTES";
          value = 64 * 1024 * 1024;
          rustType = "u64";
          kotlinType = "Long";
          doc = "A buffer's largest size, at 4 bytes a pixel; the compositor refuses bigger buffers.";
        }
        {
          name = "GUEST_PAGE";
          value = 4096;
          doc = "The size of the guest pages a PAGES commit points at.";
        }
        {
          name = "MAX_VIDEO_COMMIT";
          inherit (builtins.head (builtins.filter (e: e.name == "MAX_UNIT") video.limits.entries)) value;
          doc = "A VIDEO commit's largest dataLength: an access unit's, as on a video stream.";
        }
      ];
    };
    # Serde's rename_all can't read a constant, so HelloMsg's field names stay literal, naming this.
    hello = {
      doc = "The hello's fields offering video commits, docs/gui-protocol.md \"Video commits\".";
      targets = ["kotlin" "rust"];
      entries = [
        {
          name = "HELLO_VIDEO_CODECS";
          value = "videoCodecs";
        }
        {
          name = "HELLO_VIDEO_SURFACES";
          value = "videoSurfaces";
        }
        {
          name = "CODEC_H264";
          value = "h264";
        }
      ];
    };
    buttons = {
      doc = "POINTER_BUTTON's buttons: Linux evdev BTN_* codes, which the compositor passes through.";
      targets = ["kotlin"];
      hex = true;
      entries = [
        {
          name = "BTN_LEFT";
          value = 272;
        }
        {
          name = "BTN_RIGHT";
          value = 273;
        }
        {
          name = "BTN_MIDDLE";
          value = 274;
        }
        {
          name = "BTN_SIDE";
          value = 275;
        }
        {
          name = "BTN_EXTRA";
          value = 276;
        }
      ];
    };
    axisSources = {
      doc = "POINTER_AXIS's sources.";
      targets = ["kotlin" "rust"];
      rustType = "u8";
      entries = [
        {
          name = "AXIS_WHEEL";
          value = 0;
        }
        {
          name = "AXIS_FINGER";
          value = 1;
        }
        {
          name = "AXIS_CONTINUOUS";
          value = 2;
        }
        {
          name = "AXIS_WHEEL_TILT";
          value = 3;
        }
      ];
    };
    modifiers = {
      doc = "MODIFIERS's bits.";
      targets = ["kotlin" "rust"];
      rustType = "u8";
      entries = [
        {
          name = "MOD_SHIFT";
          bit = 0;
        }
        {
          name = "MOD_CTRL";
          bit = 1;
        }
        {
          name = "MOD_ALT";
          bit = 2;
        }
        {
          name = "MOD_LOGO";
          bit = 3;
        }
        {
          name = "MOD_CAPS";
          bit = 4;
        }
        {
          name = "MOD_NUM";
          bit = 5;
        }
      ];
    };
    icons = {
      doc = "An icon request's size bounds, in pixels; the compositor clamps others.";
      targets = ["kotlin" "rust"];
      rustType = "u32";
      entries = [
        {
          name = "MIN_ICON_SIZE";
          value = 16;
        }
        {
          name = "MAX_ICON_SIZE";
          value = 512;
        }
      ];
    };
  };

  # docs/video-protocol.md's own: its input frames and JSON type are `gui`'s.
  video = {
    frames = {
      doc = "Video stream frame types (docs/video-protocol.md).";
      targets = ["kotlin" "rust"];
      rustType = "u8";
      hex = true;
      entries = [
        {
          name = "UNIT";
          value = 80;
        }
        {
          name = "UNIT_DATA";
          value = 81;
        }
        {
          name = "KEYFRAME";
          value = 82;
        }
        {
          # `gui`'s PRESENTED is another frame, and they render into one Rust file.
          name = "PRESENTED";
          rust = "PRESENTED_UNIT";
          value = 83;
        }
      ];
    };
    limits = {
      doc = "What a video stream keeps to.";
      targets = ["kotlin" "rust"];
      rustType = "usize";
      entries = [
        {
          name = "MAX_UNIT";
          value = 16777216;
          doc = "An access unit's largest size in bytes.";
        }
        {
          name = "MAX_UNANSWERED";
          value = 3;
          rustType = "u64";
          doc = "The units the bridge keeps unanswered, at most.";
        }
      ];
    };
  };

  # Sockets, systemd fd names and the frame-buffers request, shared with nix/module.nix and nix/guest.
  paths = {
    sockets = {
      targets = ["go" "rust"];
      entries = [
        {
          name = "GuestSocket";
          value = "/run/pocketnix/guest.sock";
          doc = "Where the module's agent serves guest requests.";
        }
        {
          name = "GUISocket";
          value = "pocketnix-gui.sock";
          doc = "The compositor's GUI socket, in the session user's runtime directory.";
        }
        {
          name = "VideoSocket";
          value = "pocketnix-video.sock";
          targets = ["go"];
          doc = "The video bridge's handover socket, in the session user's runtime directory.";
        }
        {
          name = "WAYLAND_DISPLAY";
          value = "wayland-0";
          targets = ["rust"];
          doc = "The compositor's Wayland socket, in the session user's runtime directory.";
        }
      ];
    };
    # Where the module's agent keeps the phone's state; its restarts recreate the directory.
    hostState = "/run/pocketnix/host.json";
    # A remote's sockets, under $XDG_RUNTIME_DIR: not sockets' guest ones, since an agent
    # serves a user there rather than a machine, and its socket goes in that user's
    # directory. The GUI's and Wayland's stay outside `dir`, which goes when the agent's
    # unit stops: windows outlive the agent. A machine's own desktop may hold `wayland-0`.
    remote = {
      dir = "pocketnix";
      agentSocket = (values agent.remoteSockets).RemoteAgentSocket;
      guestSocket = "pocketnix/guest.sock";
      waylandDisplay = "pocketnix-wayland";
    };
    fdNames = {
      doc = "The compositor's socket-activated sockets, by their units' FileDescriptorName.";
      targets = ["rust"];
      entries = [
        {
          name = "FD_GUI";
          value = "gui";
        }
        {
          name = "FD_WAYLAND";
          value = "wayland";
        }
      ];
    };
    frameBuffers = {
      targets = ["go" "rust"];
      entries = [
        {
          name = "GuestFrameBuffers";
          value = "frame-buffers";
          doc = ''
            A guest request asking for [GuestRequest].Bytes of pinned memory for GUI frames
            (the compositor's, docs/gui-protocol.md's PAGES): answered once with a memfd
            attached and [GuestReply].Pages, then pinned until the connection closes. No idle
            deadline applies.
          '';
        }
        {
          name = "FRAMES_IN_FLIGHT";
          value = framesInFlight;
          targets = ["rust"];
          rustType = "usize";
          doc = ''
            How many of a visible window's groups may be on their way to the screen while
            its clients draw the next frame, unless `--frames-in-flight` says.
          '';
        }
        {
          name = "MaxFrameBuffers";
          value = (framesInFlight + 1) * (values gui.limits).MAX_BUFFER_BYTES;
          targets = ["go"];
          doc = ''
            Bounds one [GuestFrameBuffers] request: the compositor's set at its default
            frames in flight (a slot more than it lets fly) of the largest buffer the GUI
            protocol allows.
          '';
        }
      ];
    };
  };

  # The disk image go/internal/image reads and the module builds.
  image = {
    root = {
      targets = ["go"];
      entries = [
        {
          name = "RootLabel";
          value = "nixos";
          doc = "The label of the image's ext4 root partition.";
        }
      ];
    };
  };

  # Release names and the binary cache. A flake's nixConfig and inputs must be literals and a
  # workflow can't import anything, so those copies stay and nix/wire-release-check.nix holds
  # them to this section. A `%s` is the release's version, which Go's fmt and Kotlin's format
  # both fill in.
  release = let
    repo = "nickolaj-jepsen/pocketnix";
    tagPrefix = "v";
  in {
    repo = {
      targets = ["go" "kotlin"];
      doc = "Where a release's files are.";
      entries = [
        {
          name = "ReleaseURLFormat";
          value = "https://github.com/${repo}/releases/download/${tagPrefix}%s/";
          doc = "The base URL of a version's files, with its trailing slash.";
        }
        {
          name = "ReleaseFlakePrefix";
          value = "github:${repo}/${tagPrefix}";
          targets = ["go"];
          doc = "A flake input pinned to a release: this, then the version.";
        }
        {
          name = "ReleaseSumSuffix";
          value = ".sha256";
          doc = "Added to an asset's name, the name of its sha256sum file.";
        }
      ];
    };
    # `sums`: the release also publishes the asset's ReleaseSumSuffix file.
    assets = {
      targets = ["go" "kotlin"];
      doc = "A release's asset names.";
      entries = [
        {
          name = "ReleaseAPKFormat";
          value = "pocketnix-%s.apk";
          targets = ["go"];
          sums = true;
        }
        {
          name = "ReleaseBaseImageFormat";
          value = "pocketnix-base-%s.img.gz";
          sums = true;
        }
        {
          name = "ReleasePackageIndexFormat";
          value = "pocketnix-packages-%s.tsv.gz";
          targets = ["kotlin"];
          sums = false;
        }
        {
          name = "ReleaseQemuSourceFormat";
          value = "pocketnix-qemu-source-%s.tar.gz";
          targets = ["kotlin"];
          sums = true;
        }
      ];
    };
    flake = {
      ref = "github:${repo}";
      tag = "${tagPrefix}%s";
    };
    # `name` is the cachix-action's, in the workflows.
    cache = {
      name = "pocketnix";
      url = "https://pocketnix.cachix.org";
      key = "pocketnix.cachix.org-1:KklXzNwjpGzopowh99lwsL3IeaidLtH+Fw7wniLw9Nw=";
    };
  };
}
