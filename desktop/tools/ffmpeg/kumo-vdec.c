/*
 * Kumo desktop: decoder of the video arriving in a call (H.264 from the other side, untrusted).
 * Always run in the sandbox (see Sandbox.kt), like ffmpeg: no files, no network, no devices.
 * Built by build.sh against the same minimal FFmpeg libraries (only the H.264 decoder and swscale).
 *
 * stdin:  [u32 BE length][one H.264 access unit, Annex B] ...      (length 1 .. MAX_PACKET)
 * stdout: [u16 BE width][u16 BE height][width*height*4 bytes BGRA] per picture;
 *         [0][0][0][0] when a frame could not be decoded (Kumo then asks for a full frame).
 * Ends on EOF or on a malformed length. Never writes anything but pictures and markers on stdout.
 *
 * Part of Kumo, GPLv3 or later.
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/log.h>
#include <libavutil/pixfmt.h>
#include <libswscale/swscale.h>

#define MAX_PACKET (1 << 20)
#define MAX_SIDE 1920

static int read_full(uint8_t *b, size_t n) {
    size_t o = 0;
    while (o < n) {
        size_t r = fread(b + o, 1, n - o, stdin);
        if (r == 0) return 0;
        o += r;
    }
    return 1;
}

static int write_full(const uint8_t *b, size_t n) {
    return fwrite(b, 1, n, stdout) == n;
}

static int marker(void) {
    static const uint8_t z[4] = {0, 0, 0, 0};
    return write_full(z, 4) && fflush(stdout) == 0;
}

int main(void) {
#ifdef _WIN32
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
#endif
    av_log_set_level(AV_LOG_QUIET);
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_H264);
    if (!codec) { fputs("no h264 decoder\n", stderr); return 2; }
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) return 2;
    /* One thread, no frame reordering delay: each picture comes out as soon as its frame is in. */
    ctx->thread_count = 1;
    ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    ctx->max_pixels = (int64_t)MAX_SIDE * MAX_SIDE;
    if (avcodec_open2(ctx, codec, NULL) < 0) { fputs("decoder not opened\n", stderr); return 2; }

    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    uint8_t *packet = malloc(MAX_PACKET + 64);
    uint8_t *out = NULL;
    size_t outSize = 0;
    struct SwsContext *sws = NULL;
    int swsW = 0, swsH = 0, swsFmt = -1;
    if (!pkt || !frame || !packet) return 2;

    for (;;) {
        uint8_t hdr[4];
        if (!read_full(hdr, 4)) break;
        uint32_t len = (uint32_t)hdr[0] << 24 | (uint32_t)hdr[1] << 16 | (uint32_t)hdr[2] << 8 | hdr[3];
        if (len == 0 || len > MAX_PACKET) { fputs("bad length\n", stderr); break; }
        if (!read_full(packet, len)) break;
        memset(packet + len, 0, 64); /* padding the decoder may read */
        av_packet_unref(pkt);
        pkt->data = packet;
        pkt->size = (int)len;
        if (avcodec_send_packet(ctx, pkt) < 0) {
            avcodec_flush_buffers(ctx);
            if (!marker()) break;
            continue;
        }
        int failed = 0;
        for (;;) {
            int r = avcodec_receive_frame(ctx, frame);
            if (r != 0) { if (r != AVERROR(EAGAIN) && r != AVERROR_EOF) failed = 1; break; }
            int w = frame->width, h = frame->height;
            if (w < 16 || h < 16 || w > MAX_SIDE || h > MAX_SIDE || (frame->flags & AV_FRAME_FLAG_CORRUPT) || frame->decode_error_flags) {
                failed = 1;
                av_frame_unref(frame);
                continue;
            }
            if (!sws || w != swsW || h != swsH || frame->format != swsFmt) {
                if (sws) sws_freeContext(sws);
                sws = sws_getContext(w, h, frame->format, w, h, AV_PIX_FMT_BGRA, SWS_BILINEAR, NULL, NULL, NULL);
                swsW = w; swsH = h; swsFmt = frame->format;
                if (!sws) { failed = 1; av_frame_unref(frame); continue; }
            }
            size_t need = (size_t)w * h * 4;
            if (need > outSize) {
                free(out);
                out = malloc(need);
                outSize = out ? need : 0;
                if (!out) return 2;
            }
            uint8_t *dst[4] = {out, NULL, NULL, NULL};
            int dstStride[4] = {w * 4, 0, 0, 0};
            sws_scale(sws, (const uint8_t *const *)frame->data, frame->linesize, 0, h, dst, dstStride);
            av_frame_unref(frame);
            uint8_t wh[4] = {(uint8_t)(w >> 8), (uint8_t)w, (uint8_t)(h >> 8), (uint8_t)h};
            if (!write_full(wh, 4) || !write_full(out, need) || fflush(stdout) != 0) goto done;
        }
        if (failed && !marker()) break;
    }
done:
    if (sws) sws_freeContext(sws);
    free(out);
    free(packet);
    av_frame_free(&frame);
    av_packet_free(&pkt);
    avcodec_free_context(&ctx);
    return 0;
}
