package com.chekayo.feishuantirecall;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

final class AtomicFiles {
    private AtomicFiles() {}

    static void write(File target, byte[] data) throws IOException {
        File parent = target.getAbsoluteFile().getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("无法创建存储目录");
        File temp = File.createTempFile("write-", ".tmp", parent);
        try {
            try (FileOutputStream output = new FileOutputStream(temp)) {
                output.write(data);
                output.getFD().sync();
            }
            if (!temp.renameTo(target)) Replace26.move(temp, target);
        } catch (LinkageError unavailable) {
            throw new IOException("无法原子替换文件", unavailable);
        } finally {
            if (temp.exists()) temp.delete();
        }
    }

    private static final class Replace26 {
        static void move(File temp, File target) throws IOException {
            java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
