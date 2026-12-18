# `pocketnix-sandbox` and its profiles: a command run on an overlay of a project, whose changes the
# user reviews (go/cmd/pocketnix-sandbox).
{self}: {
  config,
  lib,
  pkgs,
  ...
}: let
  guest = config.pocketnix.guest;
  cfg = guest.sandbox;
  inherit (lib) mkOption mkEnableOption types;

  inHome = p: p != "" && lib.all (c: !lib.elem c ["" "." ".."]) (lib.splitString "/" p);
  homePaths = description:
    mkOption {
      type = types.listOf (lib.types.addCheck types.str inHome // {description = "path relative to the home, without `.` or `..`";});
      default = [];
      inherit description;
    };

  profile = types.submodule {
    options = {
      network.allowedHosts = mkOption {
        type = types.listOf types.str;
        default = [];
        example = ["api.anthropic.com" "*.npmjs.org" "192.0.2.7:8080"];
        description = ''
          What the sandbox reaches, through a proxy its programs find in
          `HTTPS_PROXY` and the like; nothing without any. Each is a host,
          `*.host` (its subdomains, not itself) or an address (IPv6 in
          brackets), with an optional `:port`; without one, ports 80 and 443.
          A name that leads to this machine is refused, unless the entry is
          `localhost` or an address. Such an entry for this machine's loopback
          works only with `NO_PROXY` and `no_proxy` emptied in
          `environment.set`, as they name the sandbox's own. A program may send
          what it read to any of them.
        '';
      };
      environment = {
        set = mkOption {
          type = types.attrsOf types.str;
          default = {};
          description = "Variables set inside. They end up in the store, which every user can read: a secret goes in `fromFiles`.";
        };
        pass = mkOption {
          type = types.listOf types.str;
          default = [];
          example = ["GOPRIVATE" "NPM_CONFIG_*"];
          description = "Variables kept from the caller, besides the terminal's and the locale's. A trailing `*` matches a prefix.";
        };
        fromFiles = mkOption {
          # Not types.path, which would copy a secret to the store.
          type = types.attrsOf types.str;
          default = {};
          example = {CLAUDE_CODE_OAUTH_TOKEN = ".config/claude-token";};
          description = "Variables set to a file's content, less one trailing newline. The file's path is absolute or relative to the home, and is read when a sandbox starts.";
        };
      };
      home = {
        copy = homePaths ''
          Files and directories copied into the sandbox's own home when it
          starts. The originals are never written, and changes to the copies go
          with the sandbox. Don't copy a login whose refresh token rotates: a
          refresh inside can end the login outside.
        '';
        readOnly = homePaths "Files and directories of the home the sandbox reads in place.";
        writable = homePaths ''
          Files and directories of the home the sandbox writes in place. Changes
          there aren't reviewed, and a program that can write another's
          settings can have it run things outside later.
        '';
      };
    };
  };

  overlaps = p: let
    paths = p.home.copy ++ p.home.readOnly ++ p.home.writable;
  in
    lib.unique (lib.concatLists (lib.imap0 (i: a:
      lib.concatLists (lib.imap0 (j: b:
        lib.optional (i != j && (a == b || lib.hasPrefix "${a}/" b)) "${a} and ${b}")
      paths))
    paths));
in {
  options.pocketnix.guest.sandbox = {
    enable = mkEnableOption ''
      `pocketnix-sandbox`, which runs a command on a project in a sandbox and
      lets you review what it changed before any of it reaches the project. It
      guards against mistakes, as a confused agent's. It is no boundary against
      hostile code, which shares the guest's kernel and user, can read the whole
      project and the logins its profile gives it, and can send both to any host
      the profile allows'';
    package = mkOption {
      type = types.package;
      # As `pocketnix.guest.package`.
      default =
        if pkgs.stdenv.buildPlatform == pkgs.stdenv.hostPlatform && self.packages ? ${pkgs.stdenv.hostPlatform.system}
        then self.packages.${pkgs.stdenv.hostPlatform.system}.pocketnix-sandbox
        else pkgs.callPackage ./go.nix (import ./sandbox-package.nix);
      defaultText = lib.literalExpression "pocketnix.packages.\${system}.pocketnix-sandbox";
      description = "The package providing `pocketnix-sandbox`.";
    };
    profiles = mkOption {
      type = types.attrsOf profile;
      default = {};
      description = "What a sandbox may reach, by the name `pocketnix-sandbox run --profile` takes. `default`, which it takes without one, always exists, and has no network and no login unless you give it some.";
    };
  };

  config = lib.mkMerge [
    {pocketnix.guest.sandbox.profiles.default = {};}
    (lib.mkIf (guest.enable && cfg.enable) {
      assertions =
        [
          {
            assertion = config.security.allowUserNamespaces;
            message = "pocketnix.guest.sandbox needs security.allowUserNamespaces";
          }
          {
            assertion = guest.user != "root";
            message = "pocketnix.guest.sandbox doesn't run as root: set pocketnix.guest.user";
          }
        ]
        ++ lib.concatLists (lib.mapAttrsToList (name: p: [
            {
              assertion = overlaps p == [];
              message = "pocketnix.guest.sandbox.profiles.${name}.home: one path holds another: ${lib.concatStringsSep ", " (overlaps p)}";
            }
            {
              assertion = !lib.any (lib.hasPrefix builtins.storeDir) (lib.attrValues p.environment.fromFiles);
              message = "pocketnix.guest.sandbox.profiles.${name}.environment.fromFiles: a file in the store is no secret; name it outside, as a string";
            }
          ])
          cfg.profiles);
      environment.systemPackages = [cfg.package];
      # `config` in go/cmd/pocketnix-sandbox decodes it, and refuses a field it doesn't know.
      environment.etc."pocketnix/sandbox.json".source = (pkgs.formats.json {}).generate "pocketnix-sandbox.json" {
        bwrap = lib.getExe pkgs.bubblewrap;
        git = lib.getExe pkgs.gitMinimal;
        less = lib.getExe pkgs.less;
        inherit (cfg) profiles;
      };
    })
  ];
}
