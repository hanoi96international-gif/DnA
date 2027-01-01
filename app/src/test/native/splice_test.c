/*
 * Test des nahtlosen Sprungs (Splice.kt) mit dem FFmpeg der App: Mitten im Film geht es bei einem späteren Schlüsselbild weiter, ohne den Decoder zu leeren.
 * Jedes Bild muss da sein, in der richtigen Reihenfolge, und genauso aussehen wie beim Dekodieren am Stück – mit 1, 4 und 16 Threads.
 * Aufruf: splice_test <datei.ts> <h264|hevc>. Die Datei hat Bildgruppen zu 50 Bildern.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavformat/avformat.h>
#include <libavutil/mem.h>

#include "dnavideo.h"

static int f_read(void *opaque, uint8_t *buf, int size) {
    size_t n = fread(buf, 1, size, (FILE *)opaque);
    return n > 0 ? (int)n : AVERROR_EOF;
}

#define MOST 1024
typedef struct {
    int count;
    int64_t pts[MOST];
    uint64_t sum[MOST];
} Seen;

static uint8_t *y, *u, *v;
static int w, h;

static uint64_t add(uint64_t sum, const uint8_t *p, int n) {
    for (int i = 0; i < n; i++) sum = (sum ^ p[i]) * 1099511628211ULL;
    return sum;
}

static void take(DnaVideo *d, Seen *s) {
    int64_t pts;
    int32_t info[6] = {0};
    while (dna_video_receive(d, &pts)) {
        if (dna_video_convert(d, y, w * h, u, v, w * h / 4, info) != 1 || s->count >= MOST) exit(1);
        s->pts[s->count] = pts;
        s->sum[s->count++] = add(add(add(14695981039346656037ULL, y, w * h), u, w * h / 4), v, w * h / 4);
    }
}

static void feed(DnaVideo *d, Seen *s, const uint8_t *data, int size, int64_t pts) {
    while (dna_video_send(d, data, size, pts) == DNA_VIDEO_SEND_FULL) take(d, s);
    take(d, s);
}

static void end(DnaVideo *d, Seen *s) {
    dna_video_drain(d);
    take(d, s);
    dna_video_close(d);
}

/* Wie Splice.kt: Aus CRA wird BLA. */
static void cut(uint8_t *data, int size) {
    for (int i = 0; i + 3 < size; i++)
        if (!data[i] && !data[i + 1] && data[i + 2] == 1 && ((data[i + 3] >> 1) & 0x3F) == 21) data[i + 3] = (data[i + 3] & 0x81) | (16 << 1);
}

int main(int argc, char **argv) {
    if (argc < 3) return 2;
    FILE *in = fopen(argv[1], "rb");
    if (!in) return 1;
    AVFormatContext *fmt = avformat_alloc_context();
    fmt->pb = avio_alloc_context(av_malloc(65536), 65536, 0, in, f_read, NULL, NULL);
    if (avformat_open_input(&fmt, NULL, NULL, NULL) < 0 || avformat_find_stream_info(fmt, NULL) < 0) return 1;
    w = fmt->streams[0]->codecpar->width;
    h = fmt->streams[0]->codecpar->height;
    y = malloc(w * h);
    u = malloc(w * h / 4);
    v = malloc(w * h / 4);
    AVPacket *pkt = av_packet_alloc(), *all[MOST];
    int packets = 0, keys[MOST], key_count = 0;
    while (av_read_frame(fmt, pkt) >= 0 && packets < MOST) {
        if (pkt->flags & AV_PKT_FLAG_KEY) keys[key_count++] = packets;
        all[packets++] = av_packet_clone(pkt);
        av_packet_unref(pkt);
    }
    if (key_count < 5) return 1;
    static Seen whole, seen;
    DnaVideo *d = dna_video_open(argv[2], NULL, 0, 0, 0, 1920, 1080, 1);
    if (!d) return 1;
    for (int i = 0; i < packets; i++) feed(d, &whole, all[i]->data, all[i]->size, all[i]->pts);
    end(d, &whole);
    int bad = whole.count != packets, runs = 0;
    for (int threads = 1; threads <= 16; threads *= 4)
        for (int leave = 3; leave < 50; leave += 7)
            for (int jump = 1; jump <= 3; jump++) {
                int from = keys[1] + leave, key = keys[1 + jump], fed = from;
                seen.count = 0;
                d = dna_video_open(argv[2], NULL, 0, 0, 0, 1920, 1080, threads);
                for (int i = 0; i < from; i++) feed(d, &seen, all[i]->data, all[i]->size, all[i]->pts);
                for (int i = key; i < packets; i++) {
                    // Was vor dem Schlüsselbild zu sehen wäre, bezieht sich auf Ausgelassenes.
                    if (all[i]->pts < all[key]->pts) continue;
                    AVPacket *p = av_packet_clone(all[i]);
                    if (i == key && !strcmp(argv[2], "hevc")) {
                        av_packet_make_writable(p);
                        cut(p->data, p->size);
                    }
                    feed(d, &seen, p->data, p->size, p->pts);
                    av_packet_free(&p);
                    fed++;
                }
                end(d, &seen);
                int order = 0, wrong = 0;
                for (int i = 0; i < seen.count; i++) {
                    if (i && seen.pts[i] <= seen.pts[i - 1]) order++;
                    int k = 0;
                    while (k < whole.count && whole.pts[k] != seen.pts[i]) k++;
                    if (k == whole.count || whole.sum[k] != seen.sum[i]) wrong++;
                }
                runs++;
                if (seen.count == fed && !order && !wrong) continue;
                bad++;
                printf("%s, %d Threads, nach %d Bildern zum %d. Schlüsselbild: %d von %d Bildern, %d in falscher Reihenfolge, %d beschädigt\n",
                       argv[1], threads, leave, jump, seen.count, fed, order, wrong);
            }
    printf("Nahtloser Sprung %s: %d von %d gut\n", argv[2], runs - bad, runs);
    return bad ? 1 : 0;
}
