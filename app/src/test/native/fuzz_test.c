/*
 * Beschädigte und böswillige Dateien (Filme und Sender kommen von fremden Servern): dieselbe Datei immer wieder an zufälligen Stellen
 * verändern, dann öffnen, beschreiben, umverpacken und Bild und Ton dekodieren. Es kommt nur darauf an, dass nirgends außerhalb des eigenen
 * Speichers gelesen oder geschrieben wird – das meldet der Compiler (-fsanitize=address,undefined) mit der Nummer des Laufs.
 *   fuzz_test <datei> <erster Lauf> <Läufe>
 */
#include <libavformat/avformat.h>
#include <libavutil/log.h>
#include <libavutil/mem.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "dnaaudio.h"
#include "dnaremux.h"
#include "dnavideo.h"

typedef struct { const uint8_t *data; int64_t size, at; } Mem;

static int m_read(void *o, uint8_t *b, int n) {
    Mem *m = o;
    int64_t left = m->size - m->at;
    if (left <= 0) return 0;
    if (n > left) n = (int)left;
    memcpy(b, m->data + m->at, n);
    m->at += n;
    return n;
}

static int64_t m_seek(void *o, int64_t off, int whence) {
    Mem *m = o;
    if (whence & AVSEEK_SIZE) return m->size;
    int64_t to = (whence & 3) == SEEK_CUR ? m->at + off : (whence & 3) == SEEK_END ? m->size + off : off;
    if (to < 0) return -1;
    return m->at = to;
}

static int f_read(void *o, uint8_t *b, int n) { int r = m_read(o, b, n); return r > 0 ? r : AVERROR_EOF; }

static uint64_t state;
static uint32_t rnd(void) { state ^= state << 13; state ^= state >> 7; state ^= state << 17; return (uint32_t)(state >> 16); }

static int sink(void *o, const uint8_t *b, int n) { unsigned *sum = o; for (int i = 0; i < n; i += 97) *sum += b[i]; return 0; }
static void cue(void *o, int s, double a, double e, const uint8_t *t, int n) { (void)s; (void)a; (void)e; sink(o, t, n); }

/** Jede dritte Datei bekommt viele einzelne falsche Bytes, die anderen eher zerrissene Stücke; der Anfang (Verzeichnis der Spuren) öfter. */
static void damage(uint8_t *d, int64_t size) {
    int hits = 1 + rnd() % 60;
    for (int i = 0; i < hits; i++) {
        int64_t range = rnd() % 3 ? size : (size < 4096 ? size : 4096);
        int64_t at = rnd() % range;
        switch (rnd() % 5) {
            case 0: d[at] ^= (uint8_t)(1u << (rnd() % 8)); break;
            case 1: d[at] = 0xFF; break;
            case 2: d[at] = (uint8_t)rnd(); break;
            case 3: for (int64_t k = at; k < size && k < at + rnd() % 64; k++) d[k] = (uint8_t)rnd(); break;
            default: {
                int64_t from = rnd() % size, n = rnd() % 512;
                if (from + n > size) n = size - from;
                if (at + n > size) n = size - at;
                memmove(d + at, d + from, n);
            }
        }
    }
}

static void remux(const uint8_t *d, int64_t size) {
    Mem m = {d, size, 0};
    char err[256], desc[1024];
    DnaRemux *r = dna_open((DnaIo){&m, m_read, m_seek}, err, sizeof(err));
    if (!r) return;
    dna_describe(r, desc, sizeof(desc));
    double b[64];
    int n = dna_boundaries(r, 4.0, b, 64);
    unsigned sum = 0;
    for (int i = 0; i + 1 < n && i < 3; i++) dna_segment_cues(r, b[i], b[i + 1], -1, rnd() % 2 ? 1 : -1, sink, cue, &sum, err, sizeof(err));
    dna_close(r);
}

static void decode(const uint8_t *d, int64_t size) {
    Mem m = {d, size, 0};
    AVFormatContext *fmt = avformat_alloc_context();
    AVIOContext *io = avio_alloc_context(av_malloc(65536), 65536, 0, &m, f_read, NULL, m_seek);
    fmt->pb = io;
    fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    if (avformat_open_input(&fmt, NULL, NULL, NULL) >= 0) {
        int v = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0), a = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
        DnaVideo *dv = NULL;
        DnaAudio *da = NULL;
        if (v >= 0) {
            AVCodecParameters *p = fmt->streams[v]->codecpar;
            dv = dna_video_open(avcodec_get_name(p->codec_id), p->extradata, p->extradata_size, p->width, p->height, 320, 180, 1);
        }
        if (a >= 0) {
            AVCodecParameters *p = fmt->streams[a]->codecpar;
            const AVCodec *c = avcodec_find_decoder(p->codec_id);
            if (c) da = dna_audio_open(c->name, p->sample_rate, p->ch_layout.nb_channels, p->extradata, p->extradata_size);
        }
        static uint8_t y[320 * 180 * 2], u[160 * 90 * 2], w[160 * 90 * 2];
        AVPacket *pkt = av_packet_alloc();
        for (int i = 0; i < 250 && av_read_frame(fmt, pkt) >= 0; i++) {
            if (pkt->stream_index == v && dv) {
                dna_video_send(dv, pkt->data, pkt->size, i);
                int64_t pts;
                int32_t info[5];
                while (dna_video_receive(dv, &pts)) {
                    if (dna_video_convert_half(dv, y, sizeof(y), u, w, sizeof(u), info) == -2) dna_video_convert(dv, y, 320 * 180, u, w, 160 * 90, info);
                    dna_video_drop(dv);
                }
            } else if (pkt->stream_index == a && da) dna_audio_decode(da, pkt->data, pkt->size, pkt->pts);
            av_packet_unref(pkt);
        }
        av_packet_free(&pkt);
        if (dv) {
            // Leeren wie vor einem Schlüsselbild und am Ende des Films.
            dna_video_drain(dv);
            int64_t pts;
            while (dna_video_receive(dv, &pts)) dna_video_drop(dv);
            dna_video_flush(dv);
        }
        dna_video_close(dv);
        dna_audio_close(da);
    }
    if (fmt) avformat_close_input(&fmt);
    av_freep(&io->buffer);
    avio_context_free(&io);
}

int main(int argc, char **argv) {
    if (argc < 4) return 2;
    av_log_set_level(AV_LOG_QUIET);
    FILE *f = fopen(argv[1], "rb");
    if (!f) return 3;
    fseek(f, 0, SEEK_END);
    int64_t size = ftell(f);
    rewind(f);
    uint8_t *whole = malloc(size), *copy = malloc(size);
    if (fread(whole, 1, size, f) != (size_t)size) return 3;
    fclose(f);
    int first = atoi(argv[2]), runs = atoi(argv[3]);
    double longest = 0;
    int slowest = 0;
    for (int i = first; i < first + runs; i++) {
        state = 0x9E3779B97F4A7C15ull * (uint64_t)(i + 1);
        memcpy(copy, whole, size);
        // Lauf 0 ist die heile Datei.
        if (i > 0) damage(copy, size);
        int64_t cut = i > 0 && rnd() % 8 == 0 ? 1 + rnd() % size : size;
        fprintf(stderr, "Lauf %d\r", i);
        struct timespec a, b;
        clock_gettime(CLOCK_MONOTONIC, &a);
        if (rnd() % 2) remux(copy, cut); else decode(copy, cut);
        if (i == 0) { remux(copy, cut); decode(copy, cut); }
        clock_gettime(CLOCK_MONOTONIC, &b);
        double s = (b.tv_sec - a.tv_sec) + (b.tv_nsec - a.tv_nsec) / 1e9;
        if (s > longest) { longest = s; slowest = i; }
    }
    printf("%s: %d Läufe, keiner außerhalb des Speichers (längster: Nr. %d, %.1f s)\n", argv[1], runs, slowest, longest);
    free(whole);
    free(copy);
    return 0;
}
