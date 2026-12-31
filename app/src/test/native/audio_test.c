/*
 * Test des Ton-Decoders der DNA Engine (dnaaudio.c) auf dem Rechner: Tonspur einer Datei paketweise dekodieren (auch
 * mehrere Pakete auf einmal, wie ein PES-Paket mit mehreren Rahmen) und prüfen, dass die ganze Dauer als PCM herauskommt und
 * jedes Stück Ton seine richtige Zeit trägt (danach richtet sich das Bild).
 * Aufruf: audio_test <datei> <decoder> <kanäle erwartet> [Pakete auf einmal, sonst 3]
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavformat/avformat.h>
#include <libavutil/mem.h>

#include "dnaaudio.h"

/* Die App-eigene FFmpeg-Bibliothek hat kein „file“-Protokoll: Datei selbst lesen (wie die App über ihr eigenes Netz). */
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

/* Zeitprüfung: Das erste Stück beginnt bei first_us, jedes weitere dort, wo der Ton davor endete. */
static long long samples = 0;
static long long first_us = AV_NOPTS_VALUE;
static long long worst_us = 0;

static void decode(DnaAudio *a, const uint8_t *data, int len, long long time_us) {
    if (first_us == AV_NOPTS_VALUE) first_us = time_us;
    int n = dna_audio_decode(a, data, len, time_us);
    if (n <= 0) return;
    long long off = dna_audio_time(a) - (first_us + samples * 1000000 / dna_audio_rate(a));
    if (off < 0) off = -off;
    if (off > worst_us) worst_us = off;
    samples += n / (2 * dna_audio_channels(a));
}

/*
 * Live springt die Zeit im Strom (neu verbunden): Der Rahmen, den der Parser von davor noch hat, darf nicht mit der alten Zeit herauskommen,
 * danach richtete sich sonst die Uhr. packet/size: ein ganzer Rahmen, frame_us: seine Dauer.
 */
static int jump_test(const char *name, const AVCodecParameters *par, const uint8_t *packet, int size, long long frame_us) {
    DnaAudio *a = dna_audio_open(name, par->sample_rate, par->ch_layout.nb_channels, par->extradata, par->extradata_size);
    int ok = a != NULL;
    long long jumps[] = {0, 3600000000LL, 1000000LL};
    for (int j = 0; j < 3 && ok; j++) {
        int heard = 0;
        for (int i = 0; i < 6; i++) {
            long long now = jumps[j] + i * frame_us;
            if (dna_audio_decode(a, packet, size, now) <= 0) continue;
            heard++;
            long long off = now - dna_audio_time(a);
            if (off < 0 || off > frame_us + 1000) {
                printf("Zeitsprung %d, Paket %d: Ton trägt %lld statt rund %lld\n", j, i, (long long)dna_audio_time(a), now);
                ok = 0;
            }
        }
        if (heard < 5) ok = 0;
    }
    dna_audio_close(a);
    return ok;
}

int main(int argc, char **argv) {
    if (argc < 4) return 2;
    FILE *in = fopen(argv[1], "rb");
    if (!in) {
        fprintf(stderr, "kann %s nicht lesen\n", argv[1]);
        return 1;
    }
    const int io_size = 64 * 1024;
    AVIOContext *io = avio_alloc_context(av_malloc(io_size), io_size, 0, in, f_read, NULL, f_seek);
    AVFormatContext *fmt = avformat_alloc_context();
    fmt->pb = io;
    if (avformat_open_input(&fmt, NULL, NULL, NULL) < 0 || avformat_find_stream_info(fmt, NULL) < 0) {
        fprintf(stderr, "kann %s nicht öffnen\n", argv[1]);
        return 1;
    }
    int idx = av_find_best_stream(fmt, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    if (idx < 0) return 1;
    AVStream *st = fmt->streams[idx];
    AVCodecParameters *par = st->codecpar;
    DnaAudio *a = dna_audio_open(argv[2], par->sample_rate, par->ch_layout.nb_channels, par->extradata, par->extradata_size);
    if (!a) {
        fprintf(stderr, "Decoder %s öffnet nicht\n", argv[2]);
        return 1;
    }
    AVPacket *pkt = av_packet_alloc();
    long long batch_us = 0;
    int packets = 0;
    // Drei Pakete hintereinander auf einmal (Parser muss sie trennen) – nicht bei FLAC/Opus/Vorbis, die nur aus
    // MKV/MP4 kommen (ein Rahmen je Paket, ohne Parser).
    int per_batch = (!strcmp(argv[2], "flac") || !strcmp(argv[2], "opus") || !strcmp(argv[2], "libopus") || !strcmp(argv[2], "vorbis")) ? 1 : 3;
    if (argc > 4) per_batch = atoi(argv[4]);
    int jump_ok = 1;
    uint8_t *batch = NULL;
    int batch_len = 0, batch_count = 0;
    while (av_read_frame(fmt, pkt) >= 0) {
        if (pkt->stream_index == idx) {
            packets++;
            if (batch_count == 0) batch_us = av_rescale_q(pkt->pts, st->time_base, (AVRational){1, 1000000});
            if (packets == 5 && pkt->duration > 0 && strcmp(argv[2], "truehd"))
                jump_ok = jump_test(argv[2], par, pkt->data, pkt->size, av_rescale_q(pkt->duration, st->time_base, (AVRational){1, 1000000}));
            batch = realloc(batch, batch_len + pkt->size);
            memcpy(batch + batch_len, pkt->data, pkt->size);
            batch_len += pkt->size;
            if (++batch_count == per_batch) {
                decode(a, batch, batch_len, batch_us);
                batch_len = 0;
                batch_count = 0;
            }
        }
        av_packet_unref(pkt);
    }
    if (batch_len > 0) decode(a, batch, batch_len, batch_us);
    double duration = fmt->duration > 0 ? fmt->duration / (double)AV_TIME_BASE : 0;
    double got = dna_audio_rate(a) > 0 ? samples / (double)dna_audio_rate(a) : 0;
    int want_channels = atoi(argv[3]);
    printf("%s: %d Pakete (je %d), %.3f s Ton von %.3f s, %d Hz, %d Kanäle (erwartet %d), Zeit bis %.1f ms daneben\n", argv[1], packets, per_batch,
           got, duration, dna_audio_rate(a), dna_audio_channels(a), want_channels, worst_us / 1000.0);
    int ok = duration > 0 && got > duration * 0.97 && got < duration * 1.03 && dna_audio_channels(a) == want_channels;
    // TrueHD: jedes Paket ist genau 1/1200 s Ton. Es darf keines fehlen, auch nicht am Anfang.
    if (!strcmp(argv[2], "truehd") && packets - samples * 1200 / 48000 > 1) ok = 0;
    // MKV rundet auf Millisekunden. Bis 0.80.5 trug Ton in AC-3, E-AC-3 und DTS die Zeit des nächsten Rahmens (32 ms daneben).
    if (worst_us > 3000 || !jump_ok) ok = 0;
    dna_audio_close(a);
    free(batch);
    av_packet_free(&pkt);
    avformat_close_input(&fmt);
    return ok ? 0 : 1;
}
