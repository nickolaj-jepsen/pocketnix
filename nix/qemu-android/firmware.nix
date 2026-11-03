# edk2 for QEMU's virt board, from QEMU's own tree: the 2 MiB image `-bios` loads, without the zeros
# that pad it to the size of a flash drive. nixpkgs' edk2 for aarch64 is built from source, and this
# one is what QEMU tests against.
{
  runCommand,
  bzip2,
  gnutar,
  xz,
  src,
}:
runCommand "pocketnix-qemu-firmware" {nativeBuildInputs = [bzip2 gnutar xz];} ''
  tar xf ${src} --wildcards --strip-components=2 '*/pc-bios/edk2-aarch64-code.fd.bz2'
  bunzip2 edk2-aarch64-code.fd.bz2
  size=$((2 * 1024 * 1024))
  if [ "$(tail -c +$((size + 1)) edk2-aarch64-code.fd | tr -d '\0' | wc -c)" != 0 ]; then
    echo "edk2-aarch64-code.fd has more than $size bytes of firmware" >&2
    exit 1
  fi
  head -c "$size" edk2-aarch64-code.fd > $out
''
