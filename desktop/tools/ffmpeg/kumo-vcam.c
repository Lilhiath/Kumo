/*
 * Kumo desktop: the computer's camera in a video call. Captures the camera (Media Foundation on
 * Windows, V4L2 on Linux), crops it to the call's 4:3 picture and encodes it to H.264 with x264
 * (baseline, no delay: what the phones' hardware decoders expect). Handles only local data (the
 * camera and Kumo's commands), never anything from the network: that is kumo-vdec's job, in the
 * sandbox. Nothing is ever written to disk.
 *
 *   kumo-vcam <width> <height> <fps> <bitrate bit/s> [--test]     (--test: a moving pattern, no camera)
 *
 * stdin (from Kumo), one byte each:  'K' next frame full  |  'B' + u32 BE bit rate  |  'Q' quit.
 * EOF (Kumo gone) also quits.
 * stdout: [u8 type][u32 BE length][payload]
 *   'S' camera started: [u16 width][u16 height]
 *   'V' encoded frame: [u8 1 = full frame][H.264 access unit, Annex B, with SPS/PPS on full frames]
 *   'P' preview for my own small window: [u16 width][u16 height][BGRA]
 *   'E' error, then exit: "nocamera" | "denied" | "busy" | "format" | "failed ..."
 *
 * Part of Kumo, GPLv3 or later (x264 is GPLv2 or later).
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <x264.h>
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>

#ifdef _WIN32
#define COBJMACROS
#include <initguid.h>
#include <windows.h>
#include <fcntl.h>
#include <io.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfobjects.h>
#include <mfreadwrite.h>
#include <mferror.h>
#else
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <pthread.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>
#endif

static volatile int quit_flag = 0;
static volatile int want_key = 0;
static volatile int new_bitrate = 0;

/* ------------------------------------------------------------------ output */

static void put16(uint8_t *b, int v) { b[0] = (uint8_t)(v >> 8); b[1] = (uint8_t)v; }

static int msg(char type, const uint8_t *a, size_t an, const uint8_t *b, size_t bn) {
    uint8_t h[5];
    uint32_t len = (uint32_t)(an + bn);
    h[0] = (uint8_t)type;
    h[1] = (uint8_t)(len >> 24); h[2] = (uint8_t)(len >> 16); h[3] = (uint8_t)(len >> 8); h[4] = (uint8_t)len;
    if (fwrite(h, 1, 5, stdout) != 5) return 0;
    if (an && fwrite(a, 1, an, stdout) != an) return 0;
    if (bn && fwrite(b, 1, bn, stdout) != bn) return 0;
    return fflush(stdout) == 0;
}

static int fail(const char *text) {
    msg('E', (const uint8_t *)text, strlen(text), NULL, 0);
    return 1;
}

/* ------------------------------------------------------------------ commands from Kumo */

static void read_commands(void) {
    for (;;) {
        int c = fgetc(stdin);
        if (c == EOF || c == 'Q') break;
        if (c == 'K') want_key = 1;
        else if (c == 'B') {
            uint8_t b[4];
            if (fread(b, 1, 4, stdin) != 4) break;
            int v = (int)((uint32_t)b[0] << 24 | (uint32_t)b[1] << 16 | (uint32_t)b[2] << 8 | b[3]);
            if (v >= 20000 && v <= 8000000) new_bitrate = v;
        }
    }
    quit_flag = 1;
}

/* ------------------------------------------------------------------ clock */

static int64_t now_ms(void) {
#ifdef _WIN32
    return (int64_t)GetTickCount64();
#else
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
#endif
}

static void sleep_ms(int ms) {
#ifdef _WIN32
    Sleep((DWORD)ms);
#else
    struct timespec t = {ms / 1000, (long)(ms % 1000) * 1000000L};
    nanosleep(&t, NULL);
#endif
}

/* ------------------------------------------------------------------ camera */

typedef struct {
    const uint8_t *data[4];
    int stride[4];
    int w, h;
    enum AVPixelFormat fmt;
} Frame;

#ifdef _WIN32

static IMFSourceReader *reader;
static IMFMediaSource *source;
static IMFMediaBuffer *cur_buf;
static IMF2DBuffer *cur_2d;
static int cam_w, cam_h;
static LONG cam_stride;
#define STREAM ((DWORD)MF_SOURCE_READER_FIRST_VIDEO_STREAM)

static const char *hr_text(HRESULT hr) {
    static char b[48];
    if (hr == E_ACCESSDENIED) return "denied";
    if (hr == (HRESULT)0xC00D3704L || hr == (HRESULT)0xC00D3EA4L || hr == (HRESULT)0xC00D3EA3L) return "busy";
    snprintf(b, sizeof b, "failed 0x%08lx", (unsigned long)hr);
    return b;
}

static int read_size(void) {
    IMFMediaType *t = NULL;
    if (FAILED(IMFSourceReader_GetCurrentMediaType(reader, STREAM, &t))) return 0;
    UINT64 fs = 0;
    UINT32 st = 0;
    IMFMediaType_GetUINT64(t, &MF_MT_FRAME_SIZE, &fs);
    cam_w = (int)(fs >> 32);
    cam_h = (int)(fs & 0xFFFFFFFF);
    cam_stride = SUCCEEDED(IMFMediaType_GetUINT32(t, &MF_MT_DEFAULT_STRIDE, &st)) ? (LONG)(INT32)st : cam_w * 4;
    IMFMediaType_Release(t);
    return cam_w >= 16 && cam_h >= 16;
}

static const char *cam_open(int want_w, int want_h) {
    HRESULT hr = CoInitializeEx(NULL, COINIT_MULTITHREADED);
    if (FAILED(hr) && hr != RPC_E_CHANGED_MODE) return hr_text(hr);
    if (FAILED(hr = MFStartup(MF_VERSION, MFSTARTUP_LITE))) return hr_text(hr);
    IMFAttributes *a = NULL;
    if (FAILED(hr = MFCreateAttributes(&a, 1))) return hr_text(hr);
    IMFAttributes_SetGUID(a, &MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE, &MF_DEVSOURCE_ATTRIBUTE_SOURCE_TYPE_VIDCAP_GUID);
    IMFActivate **devs = NULL;
    UINT32 n = 0;
    hr = MFEnumDeviceSources(a, &devs, &n);
    IMFAttributes_Release(a);
    if (FAILED(hr)) return hr_text(hr);
    if (n == 0) { CoTaskMemFree(devs); return "nocamera"; }
    hr = IMFActivate_ActivateObject(devs[0], &IID_IMFMediaSource, (void **)&source);
    for (UINT32 i = 0; i < n; i++) IMFActivate_Release(devs[i]);
    CoTaskMemFree(devs);
    if (FAILED(hr)) return hr_text(hr);

    IMFAttributes *ra = NULL;
    MFCreateAttributes(&ra, 1);
    /* Lets the reader decode (MJPEG) and convert whatever the camera gives to RGB32. */
    IMFAttributes_SetUINT32(ra, &MF_SOURCE_READER_ENABLE_VIDEO_PROCESSING, TRUE);
    hr = MFCreateSourceReaderFromMediaSource(source, ra, &reader);
    IMFAttributes_Release(ra);
    if (FAILED(hr)) return hr_text(hr);

    /* The camera mode closest above the call's size (less to convert), at 15 fps or more. */
    IMFMediaType *best = NULL;
    int64_t best_score = INT64_MAX;
    for (DWORD i = 0;; i++) {
        IMFMediaType *t = NULL;
        if (FAILED(IMFSourceReader_GetNativeMediaType(reader, STREAM, i, &t))) break;
        UINT64 fs = 0, fr = 0;
        IMFMediaType_GetUINT64(t, &MF_MT_FRAME_SIZE, &fs);
        IMFMediaType_GetUINT64(t, &MF_MT_FRAME_RATE, &fr);
        int w = (int)(fs >> 32), h = (int)(fs & 0xFFFFFFFF);
        UINT32 num = (UINT32)(fr >> 32), den = (UINT32)(fr & 0xFFFFFFFF);
        int fps = den ? (int)(num / den) : 0;
        int64_t score = (int64_t)w * h;
        if (w < want_w || h < want_h) score += (int64_t)1 << 40;
        if (fps < 15) score += (int64_t)1 << 41;
        if (w > 0 && h > 0 && score < best_score) {
            if (best) IMFMediaType_Release(best);
            best = t;
            best_score = score;
        } else IMFMediaType_Release(t);
    }
    if (best) {
        IMFSourceReader_SetCurrentMediaType(reader, STREAM, NULL, best);
        IMFMediaType_Release(best);
    }
    IMFMediaType *out = NULL;
    MFCreateMediaType(&out);
    IMFMediaType_SetGUID(out, &MF_MT_MAJOR_TYPE, &MFMediaType_Video);
    IMFMediaType_SetGUID(out, &MF_MT_SUBTYPE, &MFVideoFormat_RGB32);
    hr = IMFSourceReader_SetCurrentMediaType(reader, STREAM, NULL, out);
    IMFMediaType_Release(out);
    if (FAILED(hr)) return "format";
    IMFSourceReader_SetStreamSelection(reader, (DWORD)MF_SOURCE_READER_ALL_STREAMS, FALSE);
    IMFSourceReader_SetStreamSelection(reader, STREAM, TRUE);
    if (!read_size()) return "format";
    return NULL;
}

static void cam_release(void) {
    if (cur_2d) { IMF2DBuffer_Unlock2D(cur_2d); IMF2DBuffer_Release(cur_2d); cur_2d = NULL; }
    else if (cur_buf) IMFMediaBuffer_Unlock(cur_buf);
    if (cur_buf) { IMFMediaBuffer_Release(cur_buf); cur_buf = NULL; }
}

/* 1 = frame, 0 = none this time, -1 = camera gone (err set). */
static int cam_read(Frame *f, const char **err) {
    DWORD idx = 0, flags = 0;
    LONGLONG ts = 0;
    IMFSample *s = NULL;
    HRESULT hr = IMFSourceReader_ReadSample(reader, STREAM, 0, &idx, &flags, &ts, &s);
    if (FAILED(hr)) { *err = hr_text(hr); return -1; }
    if (flags & MF_SOURCE_READERF_ENDOFSTREAM) { if (s) IMFSample_Release(s); *err = "busy"; return -1; }
    if (flags & MF_SOURCE_READERF_CURRENTMEDIATYPECHANGED) read_size();
    if (!s) return 0;
    hr = IMFSample_ConvertToContiguousBuffer(s, &cur_buf);
    IMFSample_Release(s);
    if (FAILED(hr)) { cur_buf = NULL; return 0; }
    BYTE *p = NULL;
    LONG pitch = 0;
    if (SUCCEEDED(IMFMediaBuffer_QueryInterface(cur_buf, &IID_IMF2DBuffer, (void **)&cur_2d)) &&
        SUCCEEDED(IMF2DBuffer_Lock2D(cur_2d, &p, &pitch))) {
        f->data[0] = p;
        f->stride[0] = (int)pitch;
    } else {
        if (cur_2d) { IMF2DBuffer_Release(cur_2d); cur_2d = NULL; }
        DWORD max = 0, len = 0;
        if (FAILED(IMFMediaBuffer_Lock(cur_buf, &p, &max, &len))) { IMFMediaBuffer_Release(cur_buf); cur_buf = NULL; return 0; }
        if ((int64_t)len < (int64_t)(cam_stride < 0 ? -cam_stride : cam_stride) * cam_h) { cam_release(); return 0; }
        /* Bottom-up picture: scanline 0 is the last row in memory. */
        f->data[0] = cam_stride < 0 ? p + (int64_t)(-cam_stride) * (cam_h - 1) : p;
        f->stride[0] = (int)cam_stride;
    }
    f->data[1] = f->data[2] = NULL;
    f->stride[1] = f->stride[2] = 0;
    f->w = cam_w;
    f->h = cam_h;
    f->fmt = AV_PIX_FMT_BGR0;
    return 1;
}

static void cam_close(void) {
    cam_release();
    if (reader) IMFSourceReader_Release(reader);
    if (source) { IMFMediaSource_Shutdown(source); IMFMediaSource_Release(source); }
    MFShutdown();
}

static DWORD WINAPI command_thread(LPVOID unused) { (void)unused; read_commands(); return 0; }

#else /* Linux, V4L2 */

static int vfd = -1;
static struct { void *p; size_t n; } bufs[4];
static int nbufs = 0, cur_index = -1;
static int cam_w, cam_h, cam_stride;
static enum AVPixelFormat cam_fmt;

static int xioctl(int fd, unsigned long req, void *arg) {
    int r;
    do r = ioctl(fd, req, arg); while (r == -1 && errno == EINTR);
    return r;
}

static const char *cam_open(int want_w, int want_h) {
    char path[32];
    int denied = 0;
    for (int i = 0; i < 10 && vfd < 0; i++) {
        snprintf(path, sizeof path, "/dev/video%d", i);
        int fd = open(path, O_RDWR | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) { if (errno == EACCES) denied = 1; continue; }
        struct v4l2_capability cap;
        memset(&cap, 0, sizeof cap);
        uint32_t caps = 0;
        if (xioctl(fd, VIDIOC_QUERYCAP, &cap) == 0) caps = (cap.capabilities & V4L2_CAP_DEVICE_CAPS) ? cap.device_caps : cap.capabilities;
        if ((caps & V4L2_CAP_VIDEO_CAPTURE) && (caps & V4L2_CAP_STREAMING)) vfd = fd; else close(fd);
    }
    if (vfd < 0) return denied ? "denied" : "nocamera";
    static const uint32_t prefs[] = {V4L2_PIX_FMT_YUYV, V4L2_PIX_FMT_NV12, V4L2_PIX_FMT_YUV420};
    int ok = 0;
    for (size_t k = 0; k < sizeof prefs / sizeof prefs[0] && !ok; k++) {
        struct v4l2_format fmt;
        memset(&fmt, 0, sizeof fmt);
        fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        fmt.fmt.pix.width = (uint32_t)(want_w < 640 ? 640 : want_w);
        fmt.fmt.pix.height = (uint32_t)(want_h < 480 ? 480 : want_h);
        fmt.fmt.pix.pixelformat = prefs[k];
        fmt.fmt.pix.field = V4L2_FIELD_ANY;
        if (xioctl(vfd, VIDIOC_S_FMT, &fmt) != 0) { if (errno == EBUSY) return "busy"; continue; }
        if (fmt.fmt.pix.pixelformat != prefs[k]) continue;
        cam_w = (int)fmt.fmt.pix.width;
        cam_h = (int)fmt.fmt.pix.height;
        cam_stride = (int)fmt.fmt.pix.bytesperline;
        cam_fmt = prefs[k] == V4L2_PIX_FMT_YUYV ? AV_PIX_FMT_YUYV422 : prefs[k] == V4L2_PIX_FMT_NV12 ? AV_PIX_FMT_NV12 : AV_PIX_FMT_YUV420P;
        if (cam_stride <= 0) cam_stride = cam_fmt == AV_PIX_FMT_YUYV422 ? cam_w * 2 : cam_w;
        ok = cam_w >= 16 && cam_h >= 16;
    }
    if (!ok) return "format";
    struct v4l2_requestbuffers req;
    memset(&req, 0, sizeof req);
    req.count = 4;
    req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    req.memory = V4L2_MEMORY_MMAP;
    if (xioctl(vfd, VIDIOC_REQBUFS, &req) != 0 || req.count < 2) return errno == EBUSY ? "busy" : "failed reqbufs";
    nbufs = req.count > 4 ? 4 : (int)req.count;
    for (int i = 0; i < nbufs; i++) {
        struct v4l2_buffer b;
        memset(&b, 0, sizeof b);
        b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        b.memory = V4L2_MEMORY_MMAP;
        b.index = (uint32_t)i;
        if (xioctl(vfd, VIDIOC_QUERYBUF, &b) != 0) return "failed querybuf";
        bufs[i].n = b.length;
        bufs[i].p = mmap(NULL, b.length, PROT_READ | PROT_WRITE, MAP_SHARED, vfd, b.m.offset);
        if (bufs[i].p == MAP_FAILED) return "failed mmap";
        if (xioctl(vfd, VIDIOC_QBUF, &b) != 0) return "failed qbuf";
    }
    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (xioctl(vfd, VIDIOC_STREAMON, &type) != 0) return errno == EBUSY ? "busy" : "failed streamon";
    return NULL;
}

static void cam_release(void) {
    if (cur_index < 0) return;
    struct v4l2_buffer b;
    memset(&b, 0, sizeof b);
    b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    b.memory = V4L2_MEMORY_MMAP;
    b.index = (uint32_t)cur_index;
    xioctl(vfd, VIDIOC_QBUF, &b);
    cur_index = -1;
}

static int cam_read(Frame *f, const char **err) {
    struct pollfd p = {vfd, POLLIN, 0};
    int r = poll(&p, 1, 200);
    if (r < 0 && errno != EINTR) { *err = "busy"; return -1; }
    if (r <= 0) return 0;
    struct v4l2_buffer b;
    memset(&b, 0, sizeof b);
    b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    b.memory = V4L2_MEMORY_MMAP;
    if (xioctl(vfd, VIDIOC_DQBUF, &b) != 0) { if (errno == EAGAIN) return 0; *err = "busy"; return -1; }
    if ((int)b.index >= nbufs) return 0;
    cur_index = (int)b.index;
    const uint8_t *base = bufs[b.index].p;
    size_t need = cam_fmt == AV_PIX_FMT_YUYV422 ? (size_t)cam_stride * cam_h : (size_t)cam_stride * cam_h * 3 / 2;
    if (b.bytesused < need || bufs[b.index].n < need) { cam_release(); return 0; }
    f->w = cam_w;
    f->h = cam_h;
    f->fmt = cam_fmt;
    f->data[0] = base;
    f->stride[0] = cam_stride;
    if (cam_fmt == AV_PIX_FMT_NV12) {
        f->data[1] = base + (size_t)cam_stride * cam_h; f->stride[1] = cam_stride;
        f->data[2] = NULL; f->stride[2] = 0;
    } else if (cam_fmt == AV_PIX_FMT_YUV420P) {
        f->data[1] = base + (size_t)cam_stride * cam_h; f->stride[1] = cam_stride / 2;
        f->data[2] = f->data[1] + (size_t)(cam_stride / 2) * (cam_h / 2); f->stride[2] = cam_stride / 2;
    } else {
        f->data[1] = f->data[2] = NULL; f->stride[1] = f->stride[2] = 0;
    }
    return 1;
}

static void cam_close(void) {
    if (vfd < 0) return;
    cam_release();
    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    xioctl(vfd, VIDIOC_STREAMOFF, &type);
    for (int i = 0; i < nbufs; i++) if (bufs[i].p && bufs[i].p != MAP_FAILED) munmap(bufs[i].p, bufs[i].n);
    close(vfd);
    vfd = -1;
}

static void *command_thread(void *unused) { (void)unused; read_commands(); return NULL; }

#endif

/* ------------------------------------------------------------------ test pattern */

static uint8_t *pattern[3];

static void make_pattern(Frame *f, int w, int h, int n) {
    if (!pattern[0]) {
        pattern[0] = malloc((size_t)w * h);
        pattern[1] = malloc((size_t)w * h / 4);
        pattern[2] = malloc((size_t)w * h / 4);
    }
    int bx = (n * 6) % (w - 40), by = h / 2 - 20;
    for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++) {
            int v = (x + y + n * 3) & 255;
            if (x >= bx && x < bx + 40 && y >= by && y < by + 40) v = 235;
            pattern[0][y * w + x] = (uint8_t)v;
        }
    for (int y = 0; y < h / 2; y++)
        for (int x = 0; x < w / 2; x++) {
            pattern[1][y * (w / 2) + x] = (uint8_t)(128 + ((x - n) & 63) - 32);
            pattern[2][y * (w / 2) + x] = (uint8_t)(128 + ((y + n) & 63) - 32);
        }
    f->data[0] = pattern[0]; f->stride[0] = w;
    f->data[1] = pattern[1]; f->stride[1] = w / 2;
    f->data[2] = pattern[2]; f->stride[2] = w / 2;
    f->w = w; f->h = h; f->fmt = AV_PIX_FMT_YUV420P;
}

/* ------------------------------------------------------------------ main */

/* Centered crop of the camera picture to the call's aspect (offsets kept even for chroma). */
static void crop(Frame *f, int W, int H) {
    int cw = f->w, ch = f->h, x0 = 0, y0 = 0;
    if ((int64_t)cw * H > (int64_t)ch * W) { int nw = (int)((int64_t)ch * W / H) & ~1; x0 = ((cw - nw) / 2) & ~1; cw = nw; }
    else { int nh = (int)((int64_t)cw * H / W) & ~1; y0 = ((ch - nh) / 2) & ~1; ch = nh; }
    switch (f->fmt) {
    case AV_PIX_FMT_BGR0: f->data[0] += (int64_t)y0 * f->stride[0] + x0 * 4; break;
    case AV_PIX_FMT_YUYV422: f->data[0] += (int64_t)y0 * f->stride[0] + x0 * 2; break;
    case AV_PIX_FMT_NV12:
        f->data[0] += (int64_t)y0 * f->stride[0] + x0;
        f->data[1] += (int64_t)(y0 / 2) * f->stride[1] + x0;
        break;
    default:
        f->data[0] += (int64_t)y0 * f->stride[0] + x0;
        f->data[1] += (int64_t)(y0 / 2) * f->stride[1] + x0 / 2;
        f->data[2] += (int64_t)(y0 / 2) * f->stride[2] + x0 / 2;
    }
    f->w = cw;
    f->h = ch;
}

static void set_rate(x264_param_t *p, int bps) {
    int kbps = bps / 1000;
    if (kbps < 20) kbps = 20;
    p->rc.i_bitrate = kbps;
    p->rc.i_vbv_max_bitrate = kbps;
    p->rc.i_vbv_buffer_size = kbps / 2 > 10 ? kbps / 2 : 10;
}

int main(int argc, char **argv) {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    if (argc < 5) { fputs("usage: kumo-vcam <width> <height> <fps> <bitrate> [--test]\n", stderr); return 2; }
    int W = atoi(argv[1]) & ~1, H = atoi(argv[2]) & ~1, fps = atoi(argv[3]), bps = atoi(argv[4]);
    int test = argc > 5 && strcmp(argv[5], "--test") == 0;
    if (W < 16 || H < 16 || W > 1920 || H > 1080 || fps < 1 || fps > 60 || bps < 20000) return fail("failed arguments");

#ifdef _WIN32
    HANDLE th = CreateThread(NULL, 0, command_thread, NULL, 0, NULL);
    if (th) CloseHandle(th);
#else
    pthread_t th;
    pthread_create(&th, NULL, command_thread, NULL);
    pthread_detach(th);
#endif

    if (!test) {
        const char *e = cam_open(W, H);
        if (e) { cam_close(); return fail(e); }
    }

    x264_param_t p;
    if (x264_param_default_preset(&p, "veryfast", "zerolatency") < 0) return fail("failed preset");
    p.i_width = W;
    p.i_height = H;
    p.i_csp = X264_CSP_I420;
    p.i_fps_num = (uint32_t)fps;
    p.i_fps_den = 1;
    p.b_vfr_input = 0;
    p.i_keyint_max = fps * 2;
    p.i_keyint_min = fps;
    p.b_repeat_headers = 1;
    p.b_annexb = 1;
    p.i_threads = 1;
    p.i_log_level = X264_LOG_NONE;
    p.rc.i_rc_method = X264_RC_ABR;
    set_rate(&p, bps);
    if (x264_param_apply_profile(&p, "baseline") < 0) return fail("failed profile");
    x264_t *enc = x264_encoder_open(&p);
    if (!enc) return fail("failed encoder");
    x264_picture_t pic, out;
    if (x264_picture_alloc(&pic, X264_CSP_I420, W, H) < 0) return fail("failed picture");

    int PW = W > 320 ? 320 : W, PH = (H * PW / W) & ~1;
    uint8_t *preview = malloc((size_t)PW * PH * 4);
    struct SwsContext *in_sws = NULL, *pv_sws = sws_getContext(W, H, AV_PIX_FMT_YUV420P, PW, PH, AV_PIX_FMT_BGRA, SWS_BILINEAR, NULL, NULL, NULL);
    int in_w = 0, in_h = 0, in_fmt = -1;
    if (!preview || !pv_sws) return fail("failed scaler");

    uint8_t started[4];
    put16(started, W); put16(started + 2, H);
    int64_t last = 0, interval = 1000 / fps;
    int64_t n = 0, misses = 0;
    int sent_start = 0;

    while (!quit_flag) {
        Frame f;
        memset(&f, 0, sizeof f);
        if (test) {
            int64_t wait = last + interval - now_ms();
            if (wait > 0) sleep_ms((int)wait);
            make_pattern(&f, W, H, (int)n);
        } else {
            const char *err = NULL;
            int r = cam_read(&f, &err);
            if (r < 0) { cam_close(); return fail(err ? err : "busy"); }
            if (r == 0) { if (++misses > 50 && !sent_start) { cam_close(); return fail("busy"); } continue; }
        }
        int64_t t = now_ms();
        /* The camera usually gives 30 fps: only the call's rate is encoded. */
        if (!test && t - last < interval * 8 / 10) { cam_release(); continue; }
        last = t;
        crop(&f, W, H);
        if (!in_sws || f.w != in_w || f.h != in_h || (int)f.fmt != in_fmt) {
            if (in_sws) sws_freeContext(in_sws);
            in_sws = sws_getContext(f.w, f.h, f.fmt, W, H, AV_PIX_FMT_YUV420P, SWS_BILINEAR, NULL, NULL, NULL);
            in_w = f.w; in_h = f.h; in_fmt = (int)f.fmt;
            if (!in_sws) { if (!test) cam_close(); return fail("format"); }
        }
        sws_scale(in_sws, f.data, f.stride, 0, f.h, pic.img.plane, pic.img.i_stride);
        if (!test) cam_release();

        if (!sent_start) {
            if (!msg('S', started, 4, NULL, 0)) break;
            sent_start = 1;
        }
        int nb = new_bitrate;
        if (nb) {
            new_bitrate = 0;
            set_rate(&p, nb);
            x264_encoder_reconfig(enc, &p);
        }
        pic.i_type = want_key ? X264_TYPE_IDR : X264_TYPE_AUTO;
        want_key = 0;
        pic.i_pts = n++;
        x264_nal_t *nals = NULL;
        int nn = 0;
        int size = x264_encoder_encode(enc, &nals, &nn, &pic, &out);
        if (size > 0) {
            uint8_t key = out.b_keyframe ? 1 : 0;
            /* With b_annexb the NAL units are contiguous, start codes included. */
            if (!msg('V', &key, 1, nals[0].p_payload, (size_t)size)) break;
        }
        uint8_t *dst[4] = {preview, NULL, NULL, NULL};
        int ds[4] = {PW * 4, 0, 0, 0};
        sws_scale(pv_sws, (const uint8_t *const *)pic.img.plane, pic.img.i_stride, 0, H, dst, ds);
        uint8_t wh[4];
        put16(wh, PW); put16(wh + 2, PH);
        if (!msg('P', wh, 4, preview, (size_t)PW * PH * 4)) break;
    }
    if (!test) cam_close();
    x264_picture_clean(&pic);
    x264_encoder_close(enc);
    return 0;
}
