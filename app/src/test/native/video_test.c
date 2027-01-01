/*
 * Test des eigenen Bild-Decoders (dnavideo.c) auf dem Rechner: die Bilder einer Datei dekodieren und mit denen vergleichen, die
 * das Programm ffmpeg daraus macht (yuv420p am Stück). Alle Bilder müssen da sein, in der Reihenfolge der Anzeige, und gleich
 * aussehen (kleine Rundungsunterschiede sind erlaubt). Dasselbe noch einmal mit vier Threads, die je ein Bild zurückhalten, und nach
 * dem Leeren noch einmal von vorn: So geht es nach einem Sprung zum Schlüsselbild weiter.
 * Aufruf: video_test <datei> <decoder> <vergleich.yuv> [Halbbilder: 0 = keine, 1 = oberes zuerst, 2 = unteres zuerst]
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavformat/avformat.h>
#include <libavutil/mem.h>

#include "dnavideo.h"

/* Die App-eigene FFmpeg-Bibliothek hat kein „file“-Protokoll: Datei selbst lesen. */
static int f_read(void *opaque, uint8_t *buf, int size) {
    size_t n = fread(buf, 1, size, (FILE *)opaque);
    return n > 0 ? (int)n : AVERROR_EOF;
}

static int64_t f_seek(void *opaque, int64_t offset, int whence) {
    FILE *f = opaque;
    if (whence == AVSEEK_SIZE) {
        long at = ftell(f);
        fseek(f, 0, SEEK_END);
        long size = ftell(f);
        fseek(f, at, SEEK_SET);
        return size;
    }
    return fseek(f, offset, whence & ~AVSEEK_FORCE) == 0 ? ftell(f) : -1;
}

typedef struct {
    FILE *ref;
    int w, h, frames, extra, fields, wrong;
    double worst;
    uint8_t *y, *u, *v, *want;
} Check;

static void take(DnaVideo *d, Check *c) {
    int64_t pts;
    int32_t info[6] = {0};
    int size = c->w * c->h;
    while (dna_video_receive(d, &pts)) {
        if (dna_video_convert(d, c->y, size, c->u, c->v, size / 4, info) != 1) {
            fprintf(stderr, "Bild %d nicht umgerechnet (%dx%d)\n", c->frames, info[0], info[1]);
            exit(1);
        }
        if (info[0] != c->w || info[1] != c->h) {
            fprintf(stderr, "Bild %d hat %dx%d\n", c->frames, info[0], info[1]);
            exit(1);
        }
        if (info[5] != c->fields) c->wrong++;
        if (fread(c->want, 1, size * 3 / 2, c->ref) != (size_t)size * 3 / 2) {
            c->extra++;
            continue;
        }
        double sum = 0;
        for (int i = 0; i < size; i++) sum += abs(c->y[i] - c->want[i]);
        for (int i = 0; i < size / 4; i++) sum += abs(c->u[i] - c->want[size + i]) + abs(c->v[i] - c->want[size * 5 / 4 + i]);
        sum /= size * 1.5;
        if (sum > c->worst) c->worst = sum;
        c->frames++;
    }
}

int main(int argc, char **argv) {
    if (argc < 4) return 2;
    FILE *in = fopen(argv[1], "rb");
    Check c = {fopen(argv[3], "rb")};
    if (!in || !c.ref) {
        fprintf(stderr, "kann %s oder %s nicht lesen\n", argv[1], argv[3]);
        return 1;
    }
    const int io_size = 64 * 1024;
    AVFormatContext *fmt = avformat_alloc_context();
    fmt->pb = avio_alloc_context(av_malloc(io_size), io_size, 0, in, f_read, NULL, f_seek);
    if (avformat_open_input(&fmt, NULL, NULL, NULL) < 0) {
        fprintf(stderr, "kein Film: %s\n", argv[1]);
        return 1;
    }
    int track = -1;
    for (unsigned i = 0; i < fmt->nb_streams; i++)
        if (track < 0 && fmt->streams[i]->codecpar->codec_type == AVMEDIA_TYPE_VIDEO) track = (int)i;
    if (track < 0) return 1;
    AVCodecParameters *par = fmt->streams[track]->codecpar;
    c.w = par->width;
    c.h = par->height;
    c.fields = argc > 4 ? atoi(argv[4]) : 0;
    int size = c.w * c.h;
    c.y = malloc(size);
    c.u = malloc(size / 4);
    c.v = malloc(size / 4);
    c.want = malloc(size * 3 / 2);
    AVPacket *pkt = av_packet_alloc();
    AVPacket *all[4096];
    int packets = 0;
    while (av_read_frame(fmt, pkt) >= 0) {
        if (pkt->stream_index == track && pkt->size > 0 && packets < 4096) all[packets++] = av_packet_clone(pkt);
        av_packet_unref(pkt);
    }
    int ok = packets > 0;
    for (int threads = 1; threads <= 4; threads += 3) {
        DnaVideo *d = dna_video_open(argv[2], par->extradata, par->extradata_size, c.w, c.h, 1920, 1080, threads);
        if (!d) {
            fprintf(stderr, "Decoder %s fehlt\n", argv[2]);
            return 1;
        }
        for (int round = 0; round < 2; round++) {
            c.frames = c.extra = 0;
            rewind(c.ref);
            for (int i = 0; i < packets; i++) {
                while (dna_video_send(d, all[i]->data, all[i]->size, i * 40000LL) == DNA_VIDEO_SEND_FULL) take(d, &c);
                take(d, &c);
            }
            int before = c.frames;
            dna_video_drain(d);
            take(d, &c);
            dna_video_flush(d);
            printf("%-12s %s, %d Threads: %d Bilder hinein, %d gleich verglichen (%d erst beim Leeren), größte Abweichung %.2f\n",
                   argv[2], argv[1], threads, packets, c.frames, c.frames - before, c.worst);
            if (c.wrong) printf("%-12s %s: %d Bilder mit falschen Angaben zu den Halbbildern\n", argv[2], argv[1], c.wrong);
            ok = ok && c.frames == packets && c.extra == 0 && c.worst < 2.0 && !c.wrong;
        }
        dna_video_close(d);
    }
    return ok ? 0 : 1;
}
