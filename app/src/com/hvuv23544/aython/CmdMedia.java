package com.hvuv23544.aython;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaPlayer;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;

/**
 * ffmpeg / ffplay。
 *
 * 两条路径：
 *   1) APK 里带了 ffmpeg（lib/<abi>/libffmpeg.so，见 scripts/fetch-ffmpeg.sh）：
 *      真的把参数原样交给 ffmpeg 跑，输出实时回流到终端；ffplay 则是
 *      `ffmpeg -i in -f s16le -` → JNI 泵 → AudioTrack 出声。
 *   2) 没带：退回系统 MediaCodec/MediaPlayer，只支持「不改码流」的转封装与
 *      probe，并且会明确告诉你哪一项不支持 —— 不假装支持。
 */
final class CmdMedia {

    private static volatile Process proc;
    private static volatile MediaPlayer player;
    private static volatile AudioTrack track;

    private CmdMedia() {}

    /* ----------------------------- ffmpeg ----------------------------- */

    static int ffmpeg(Shell sh, String[] a) {
        File bin = AythonBridge.ffmpegBinary();
        if (bin != null) return runFfmpeg(sh, bin, a);
        return ffmpegFallback(sh, a);
    }

    private static int runFfmpeg(Shell sh, File bin, String[] a) {
        String[] cmd = new String[a.length + 1];
        cmd[0] = bin.getAbsolutePath();
        System.arraycopy(a, 0, cmd, 1, a.length);
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(sh.cwd());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            proc = p;
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                sh.write(line + "\n");
                if (sh.interrupted()) { p.destroy(); break; }
            }
            int code = p.waitFor();
            proc = null;
            return code;
        } catch (Throwable t) {
            sh.err("ffmpeg: " + t.getMessage());
            return 1;
        }
    }

    /* ----------------------------- ffplay ----------------------------- */

    static int ffplay(Shell sh, String[] a) {
        String path = null;
        for (String s : a) if (!s.startsWith("-")) { path = s; break; }
        if (path == null) { sh.err(Res.s(R.string.cmdmedia_01)); return 1; }
        File f = sh.resolveInHome(path);
        if (f == null || !f.exists()) { sh.err(Res.s(R.string.cmdmedia_02) + path); return 1; }

        stop();
        File bin = AythonBridge.ffmpegBinary();
        return bin != null ? playPcm(sh, bin, f) : playSystem(sh, f);
    }

    /** ffmpeg 解码成裸 PCM → JNI → AudioTrack */
    private static int playPcm(Shell sh, File bin, File f) {
        final int rate = 44100, ch = 2, bytesPerFrame = 4;
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    bin.getAbsolutePath(), "-nostdin", "-v", "error",
                    "-i", f.getAbsolutePath(),
                    "-f", "s16le", "-acodec", "pcm_s16le",
                    "-ar", String.valueOf(rate), "-ac", String.valueOf(ch), "-");
            pb.redirectErrorStream(false);
            final Process p = pb.start();
            proc = p;

            // ffmpeg 的 stderr 单独抽干，真出错时才回显
            Thread err = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getErrorStream(), "UTF-8"))) {
                    String line;
                    while ((line = r.readLine()) != null) sh.err("[ffmpeg] " + line);
                } catch (Throwable ignored) { }
            }, "ffplay-err");
            err.setDaemon(true);
            err.start();

            int min = AudioTrack.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int buf = Math.max(min, rate * bytesPerFrame / 2);
            AudioTrack t;
            if (Build.VERSION.SDK_INT >= 26) {
                t = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                .build())
                        .setBufferSizeInBytes(buf)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
            } else {
                t = new AudioTrack(android.media.AudioManager.STREAM_MUSIC, rate,
                        AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                        buf, AudioTrack.MODE_STREAM);
            }
            track = t;
            t.play();
            AythonBridge.nativeAudioPump(t, p.getInputStream(), 8192);

            sh.write("[ffplay] " + f.getName() + Res.s(R.string.cmdmedia_03)
                    + Res.s(R.string.cmdmedia_04) + rate + "Hz/" + ch + Res.s(R.string.cmdmedia_05));
            sh.write(Res.s(R.string.cmdmedia_06));
            return 0;
        } catch (Throwable t) {
            sh.err("ffplay: " + t.getMessage());
            stop();
            return 1;
        }
    }

    /** 没 ffmpeg 时的兜底：MediaPlayer 直接放，音频照样落到 AudioTrack */
    private static int playSystem(Shell sh, File f) {
        try {
            final MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(f.getAbsolutePath());
            mp.setOnCompletionListener(p -> {
                try { p.release(); } catch (Throwable ignored) { }
                sh.write(Res.s(R.string.cmdmedia_07));
            });
            mp.setOnErrorListener((p, what, extra) -> {
                sh.err(Res.s(R.string.cmdmedia_08) + what);
                try { p.release(); } catch (Throwable ignored) { }
                return true;
            });
            mp.prepare();
            mp.start();
            player = mp;
            int ms = mp.getDuration();
            sh.write(Res.s(R.string.cmdmedia_09) + f.getName()
                    + (ms > 0 ? Res.s(R.string.cmdmedia_10) + (ms / 1000) + Res.s(R.string.cmdmedia_11) : "")
                    + Res.s(R.string.cmdmedia_12));
            return 0;
        } catch (Throwable t) {
            sh.err(Res.s(R.string.cmdmedia_13) + t.getMessage() + Res.s(R.string.cmdcoder_32));
            return 1;
        }
    }

    static void stop() {
        AythonBridge.nativeAudioStop();
        if (track != null) {
            try { track.pause(); track.flush(); track.release(); } catch (Throwable ignored) { }
            track = null;
        }
        if (proc != null) {
            try { proc.destroy(); } catch (Throwable ignored) { }
            proc = null;
        }
        if (player != null) {
            try { player.stop(); } catch (Throwable ignored) { }
            try { player.release(); } catch (Throwable ignored) { }
            player = null;
        }
    }

    /* --------------------- 没有 ffmpeg 时的降级路径 --------------------- */

    private static int ffmpegFallback(Shell sh, String[] a) {
        String in = null, out = null;
        boolean copy = false, noVideo = false, noAudio = false;
        for (int i = 0; i < a.length; i++) {
            String s = a[i];
            if ("-i".equals(s) && i + 1 < a.length) in = a[++i];
            else if ("-c".equals(s) && i + 1 < a.length) { if ("copy".equals(a[++i])) copy = true; }
            else if ("-vn".equals(s)) noVideo = true;
            else if ("-an".equals(s)) noAudio = true;
            else if ("-y".equals(s) || "-hide_banner".equals(s)) { /* 忽略 */ }
            else if ("-loglevel".equals(s)) { if (i + 1 < a.length) i++; }
            else if (s.startsWith("-")) {
                if (i + 1 < a.length && !a[i + 1].startsWith("-")) i++;
            } else out = s;
        }
        if (in == null) {
            sh.err(Res.s(R.string.cmdmedia_14));
            sh.err(Res.s(R.string.cmdmedia_15));
            return 1;
        }
        File inf = sh.resolveInHome(in);
        if (inf == null || !inf.exists()) { sh.err(Res.s(R.string.cmdmedia_16) + in); return 1; }
        if (out == null) return probe(sh, inf);

        File outf = sh.resolveInHome(out);
        if (outf == null) { sh.err(Res.s(R.string.cmdmedia_17)); return 1; }
        if (!copy) {
            sh.err(Res.s(R.string.cmdmedia_18));
            return 1;
        }
        return remux(sh, inf, outf, !noVideo, !noAudio);
    }

    private static int probe(Shell sh, File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            sh.write("Input #0, " + f.getName() + ", " + CmdLs.human(f.length()) + "\n");
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                long dur = mf.containsKey(MediaFormat.KEY_DURATION)
                        ? mf.getLong(MediaFormat.KEY_DURATION) / 1000 : -1;
                sh.write("  Stream #" + i + ": " + mime
                        + (dur >= 0 ? ", " + dur + " ms" : "") + "\n");
            }
            return 0;
        } catch (Throwable t) {
            sh.err(Res.s(R.string.cmdmedia_19) + t.getMessage() + Res.s(R.string.cmdcoder_32));
            return 1;
        } finally {
            ex.release();
        }
    }

    private static int remux(Shell sh, File in, File out, boolean withVideo, boolean withAudio) {
        MediaExtractor ex = new MediaExtractor();
        MediaMuxer mux = null;
        try {
            ex.setDataSource(in.getAbsolutePath());
            mux = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            int[] map = new int[ex.getTrackCount()];
            java.util.Arrays.fill(map, -1);
            int tracks = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                boolean video = mime != null && mime.startsWith("video/");
                boolean audio = mime != null && mime.startsWith("audio/");
                if ((video && !withVideo) || (audio && !withAudio) || (!video && !audio)) continue;
                map[i] = mux.addTrack(mf);
                tracks++;
            }
            if (tracks == 0) { sh.err(Res.s(R.string.cmdmedia_20)); return 1; }
            mux.start();

            ByteBuffer buf = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long written = 0;
            for (int i = 0; i < map.length; i++) {
                if (map[i] < 0) continue;
                ex.selectTrack(i);
                buf.clear();
                while (true) {
                    int size = ex.readSampleData(buf, 0);
                    if (size < 0) break;
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = ex.getSampleTime();
                    info.flags = ex.getSampleFlags();
                    mux.writeSampleData(map[i], buf, info);
                    written += size;
                    if (!ex.advance()) break;
                }
                ex.unselectTrack(i);
            }
            sh.write(Res.s(R.string.cmdmedia_21) + CmdLs.human(written) + " → " + sh.relPath(out) + "\n");
            return 0;
        } catch (Throwable t) {
            sh.err(Res.s(R.string.cmdmedia_22) + t.getMessage() + Res.s(R.string.cmdmedia_23));
            return 1;
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
            if (mux != null) {
                try { mux.stop(); } catch (Throwable ignored) { }
                try { mux.release(); } catch (Throwable ignored) { }
            }
        }
    }
}
