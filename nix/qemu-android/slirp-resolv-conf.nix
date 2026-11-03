# libslirp, reading the host's resolver from $SLIRP_RESOLV_CONF: Android has no /etc/resolv.conf, and
# no QEMU option names another. It re-stats the file about once a second, so its writer may replace it.
libslirp:
libslirp.overrideAttrs (old: {
  postPatch =
    (old.postPatch or "")
    + ''
      substituteInPlace src/slirp.c \
        --replace-fail '#define RESOLV_CONF_PATH "/etc/resolv.conf"' \
          '#define RESOLV_CONF_PATH (getenv("SLIRP_RESOLV_CONF") ? getenv("SLIRP_RESOLV_CONF") : "/etc/resolv.conf")'
      grep -q '#include <stdlib.h>' src/slirp.c || sed -i '1i #include <stdlib.h>' src/slirp.c
    '';
})
