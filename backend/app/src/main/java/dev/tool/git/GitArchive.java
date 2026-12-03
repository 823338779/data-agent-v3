package dev.tool.git;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;

/** 索引 GitHub 归档内的普通文件和目录，所有文件均留在 ZIP 内。 */
final class GitArchive {
    private static final int ENTRY_LIMIT = 50_000;
    private static final long TOTAL_BYTES = 256L * 1024 * 1024;
    final Path path;
    // Git 按无符号 UTF-8 字节排序；目录以 / 结尾参与比较。
    final NavigableMap<String, String> types = new TreeMap<>((a, b) ->
            Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)));
    private String prefix;
    private long indexedChars;

    GitArchive(Path path, boolean verifyContent) throws IOException {
        this.path = path;
        try (ZipFile zip = new ZipFile(path.toFile())) {
            if (zip.size() == 0 || zip.size() > ENTRY_LIMIT) throw invalid();
            try (var metadata = org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(path).get()) {
                Enumeration<ZipArchiveEntry> entries = metadata.getEntries();
                var seen = new HashSet<String>();
                byte[] buffer = new byte[8192];
                long total = 0;
                while (entries.hasMoreElements()) {
                    ZipArchiveEntry entry = entries.nextElement();
                    String full = entry.getName();
                    int slash = full.indexOf('/');
                    if (slash <= 0 || !GitRepository.validPath(full.substring(0, slash)) || !seen.add(full)) throw invalid();
                    if (prefix == null) prefix = full.substring(0, slash + 1);
                    if (!full.startsWith(prefix)) throw invalid();
                    String name = full.substring(prefix.length());
                    if (name.equals("/")) throw invalid();
                    if (entry.isDirectory() && !name.isEmpty()) name = name.substring(0, name.length() - 1);
                    if (!name.isEmpty() && !GitRepository.validPath(name)) throw invalid();
                    int mode = entry.getUnixMode() & 0170000;
                    boolean ordinary = mode == 0 || mode == (entry.isDirectory() ? 0040000 : 0100000);
                    String type = ordinary ? (entry.isDirectory() ? "directory" : "file") : "unsupported";
                    if (!name.isEmpty()) add(name, type);
                    ZipEntry record = zip.getEntry(full);
                    if (record == null || record.getSize() < 0 || record.getSize() > TOTAL_BYTES - total) throw invalid();
                    total += record.getSize();
                    if (verifyContent) verify(zip, record, buffer);
                }
            }
        }
    }

    private void add(String name, String type) throws IOException {
        int end = 0;
        do {
            end = name.indexOf('/', end + 1);
            String key = end == -1 ? name : name.substring(0, end);
            String kind = end == -1 ? type : "directory";
            String existing = typeOf(key);
            if (existing == null) {
                types.put("directory".equals(kind) ? key + "/" : key, kind);
                indexedChars += key.length();
                if (types.size() > ENTRY_LIMIT || indexedChars > 16 * 1024 * 1024) throw invalid();
            } else if (!existing.equals(kind)) throw invalid();
        } while (end != -1);
    }

    String typeOf(String name) {
        String type = types.get(name);
        return type == null ? types.get(name + "/") : type;
    }

    private static void verify(ZipFile zip, ZipEntry entry, byte[] buffer) throws IOException {
        CRC32 crc = new CRC32();
        long actual = 0;
        try (InputStream input = zip.getInputStream(entry)) {
            for (int count; (count = input.read(buffer)) != -1;) {
                actual += count;
                if (actual > entry.getSize()) throw invalid();
                crc.update(buffer, 0, count);
            }
        }
        if (actual != entry.getSize() || crc.getValue() != entry.getCrc()) throw invalid();
    }

    InputStream stream(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(prefix + name);
        if (entry == null) throw invalid();
        return zip.getInputStream(entry);
    }

    private static IOException invalid() { return new IOException("无效或超出大小限制的 GitHub ZIP 归档"); }
}
