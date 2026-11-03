// x264 and libyuv behind a small C ABI: x264_param_t's layout and x264's versioned symbol names
// belong to its header, so nothing in Rust restates them.
#include <stdint.h>
#include <stdlib.h>
#include <x264.h>
#include <libyuv.h>

typedef struct {
    x264_t *x264;
    x264_picture_t in, out;
} pnv_encoder;

pnv_encoder *pnv_encoder_open(int width, int height, int max_kbps) {
    x264_param_t p;
    if (x264_param_default_preset(&p, "ultrafast", "zerolatency") < 0) {
        return NULL;
    }
    p.i_width = width;
    p.i_height = height;
    p.i_csp = X264_CSP_NV12;
    p.i_log_level = X264_LOG_WARNING;
    // More threads lose on the phone: 134.8 fps with one against 28.4 with two, as spreading a
    // lone busy guest thread over vCPUs lands work on its little cores.
    p.i_threads = 1;
    p.i_lookahead_threads = 1;
    p.b_sliced_threads = 0;
    p.b_annexb = 1;
    p.b_repeat_headers = 1;
    p.i_bframe = 0;
    p.i_keyint_max = X264_KEYINT_MAX_INFINITE;
    p.i_scenecut_threshold = 0;
    p.b_vfr_input = 0;
    // VBV reads the rate as a frame's budget: the output's refresh is the ceiling on frames.
    p.i_fps_num = 60;
    p.i_fps_den = 1;
    p.rc.i_rc_method = X264_RC_CRF;
    p.rc.f_rf_constant = 20;
    if (max_kbps > 0) {
        p.rc.i_vbv_max_bitrate = max_kbps;
        p.rc.i_vbv_buffer_size = max_kbps / 2;
    }
    // smpte170m, 6 in H.273's tables, and limited range: what libyuv's ARGBToNV12 makes.
    p.vui.b_fullrange = 0;
    p.vui.i_colorprim = 6;
    p.vui.i_transfer = 6;
    p.vui.i_colmatrix = 6;

    pnv_encoder *e = calloc(1, sizeof *e);
    if (e == NULL) {
        return NULL;
    }
    e->x264 = x264_encoder_open(&p);
    if (e->x264 == NULL) {
        free(e);
        return NULL;
    }
    x264_picture_init(&e->in);
    e->in.img.i_csp = X264_CSP_NV12;
    e->in.img.i_plane = 2;
    return e;
}

// Encodes one NV12 picture. Returns the access unit's size, with *data valid until the next call, or
// a negative number on failure. A size of 0 can't come from these settings, which delay nothing.
int pnv_encoder_encode(pnv_encoder *e, uint8_t *y, uint8_t *uv, int stride, int64_t pts, int idr, uint8_t **data, int *keyframe) {
    e->in.img.plane[0] = y;
    e->in.img.plane[1] = uv;
    e->in.img.i_stride[0] = stride;
    e->in.img.i_stride[1] = stride;
    e->in.i_pts = pts;
    e->in.i_type = idr ? X264_TYPE_IDR : X264_TYPE_AUTO;
    x264_nal_t *nal;
    int count;
    int size = x264_encoder_encode(e->x264, &nal, &count, &e->in, &e->out);
    if (size <= 0) {
        return size < 0 ? size : -1;
    }
    // x264 keeps a picture's NAL payloads contiguous.
    *data = nal[0].p_payload;
    *keyframe = e->out.b_keyframe;
    return size;
}

void pnv_encoder_close(pnv_encoder *e) {
    x264_encoder_close(e->x264);
    free(e);
}

// libyuv's names go by the little-endian word: its ARGB is wl_shm's xrgb8888. Both are BT.601 limited.
int pnv_argb_to_nv12(const uint8_t *src, int stride, uint8_t *y, uint8_t *uv, int y_stride, int width, int height) {
    return ARGBToNV12(src, stride, y, y_stride, uv, y_stride, width, height);
}

int pnv_abgr_to_nv12(const uint8_t *src, int stride, uint8_t *y, uint8_t *uv, int y_stride, int width, int height) {
    return ABGRToNV12(src, stride, y, y_stride, uv, y_stride, width, height);
}
