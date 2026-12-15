package com.allcanlisten.catalog;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AudioStorageService {
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of("wav", "mp3", "m4a", "ogg", "flac", "aac");

    private final Path rootDir;

    public AudioStorageService(
            @Value("${app.catalog.storage-dir:${java.io.tmpdir}/allcanlisten-catalog}") String storageDir) {
        this.rootDir = Path.of(storageDir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.rootDir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create catalog storage directory", e);
        }
    }

    public record StoredAudio(String storageKey, String sha256, long sizeBytes, String mimeType) {}
    public record AudioSlice(byte[] data, long start, long end, long totalSize) {}

    public StoredAudio storeDemoWav(String filename, int seconds, int freqHz) {
        Path target = resolveSafe("demo/" + filename);
        try {
            Files.createDirectories(target.getParent());
            byte[] wav = generateToneWav(seconds, freqHz);
            if (!Files.exists(target)) {
                Files.write(target, wav);
            } else {
                wav = Files.readAllBytes(target);
            }
            return new StoredAudio("demo/" + filename, SessionService.sha256Hex(wav), wav.length, "audio/wav");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write demo audio " + filename, e);
        }
    }

    public StoredAudio storePersonalAudio(String originalFilename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("音频文件不能为空");
        }
        String ext = extractExtension(originalFilename);
        if (!ALLOWED_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("不支持的音频格式: " + ext);
        }
        String key = "personal/" + UUID.randomUUID() + "." + ext;
        Path target = resolveSafe(key);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
            return new StoredAudio(key, SessionService.sha256Hex(bytes), bytes.length, mimeForExt(ext));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to store personal audio", e);
        }
    }

    public AudioSlice readSlice(String storageKey, Long rangeStart, Long rangeEnd) {
        Path target = resolveSafe(storageKey);
        if (!Files.exists(target)) return null;
        try {
            long total = Files.size(target);
            long start = rangeStart == null ? 0 : Math.max(0, rangeStart);
            if (start >= total) return null;
            long end = rangeEnd == null ? total - 1 : Math.min(total - 1, rangeEnd);
            if (end < start) return null;
            int len = Math.toIntExact(end - start + 1);
            byte[] data = new byte[len];
            try (RandomAccessFile raf = new RandomAccessFile(target.toFile(), "r")) {
                raf.seek(start);
                raf.readFully(data);
            }
            return new AudioSlice(data, start, end, total);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read audio " + storageKey, e);
        }
    }

    private Path resolveSafe(String storageKey) {
        Path resolved = rootDir.resolve(storageKey).normalize();
        if (!resolved.startsWith(rootDir)) {
            throw new IllegalArgumentException("Invalid storage key");
        }
        return resolved;
    }

    private static String extractExtension(String filename) {
        if (filename == null || !filename.contains(".")) return "wav";
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
    }

    private static String mimeForExt(String ext) {
        return switch (ext) {
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            case "ogg" -> "audio/ogg";
            case "flac" -> "audio/flac";
            case "aac" -> "audio/aac";
            default -> "audio/wav";
        };
    }

    private static byte[] generateToneWav(int seconds, int freqHz) {
        int sampleRate = 8000;
        int dataSize = sampleRate * seconds;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes()).putInt(36 + dataSize).put("WAVE".getBytes());
        buf.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(sampleRate).putInt(sampleRate).putShort((short) 1).putShort((short) 8);
        buf.put("data".getBytes()).putInt(dataSize);
        for (int i = 0; i < dataSize; i++) {
            double angle = 2.0 * Math.PI * freqHz * i / sampleRate;
            buf.put((byte) (128 + (int) (18 * Math.sin(angle))));
        }
        return buf.array();
    }
}
