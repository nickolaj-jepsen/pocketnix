fn main() {
    println!("cargo:rerun-if-changed=shim/encoder.c");
    cc::Build::new().file("shim/encoder.c").warnings(true).warnings_into_errors(true).compile("pocketnix_video_shim");
    println!("cargo:rustc-link-lib=x264");
    println!("cargo:rustc-link-lib=yuv");
}
