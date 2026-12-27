# Every NixOS test's node (`defaults`), without the documentation nobody reads in one: its builds
# outlast most of the tests, and are done again whenever a package on the node changes.
{
  # The options-doc check renders the options.
  documentation.nixos.enable = false;
  # What fish turns on, and makes from every man page.
  documentation.man.cache = {
    enable = false;
    generateAtRuntime = false;
  };
  programs.fish.generateCompletions = false;
}
