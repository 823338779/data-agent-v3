package com.dataagent.sandbox;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 远端卷顶层属于 root；执行用户只能写 output 目录。 */
final class PythonScriptArchive {
    private PythonScriptArchive() {
    }

    static byte[] create(String code) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream archive = new TarArchiveOutputStream(bytes)) {
            entry(archive, "script/", 0555, new byte[0]);
            entry(archive, "script/main.py", 0444, code.getBytes(StandardCharsets.UTF_8));
            entry(archive, "output/", 0777, new byte[0]);
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建 Python 脚本归档", failure);
        }
        return bytes.toByteArray();
    }

    static byte[] createWorkspaceDir() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream archive = new TarArchiveOutputStream(bytes)) {
            TarArchiveEntry root = new TarArchiveEntry("./");
            root.setMode(0777);
            root.setUserId(10001);
            root.setGroupId(10001);
            archive.putArchiveEntry(root);
            archive.closeArchiveEntry();
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建工作区初始化归档", failure);
        }
        return bytes.toByteArray();
    }

    private static void entry(TarArchiveOutputStream archive, String name, int mode, byte[] content) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setMode(mode);
        entry.setSize(content.length);
        archive.putArchiveEntry(entry);
        archive.write(content);
        archive.closeArchiveEntry();
    }
}
