# nix/go.nix's arguments for `pocketnix-sandbox`. The tag is there because without one the build
# makes the agent's eBPF objects, with clang.
{
  pname = "pocketnix-sandbox";
  subPackages = ["cmd/pocketnix-sandbox"];
  tags = ["remote"];
}
