package com.sysadminanywhere.m3.runtime;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

final class MountedShare {
    static final String MARKER=".m3-smb";
    private MountedShare() {}

    static boolean available(Path path) {
        return path.isAbsolute() && Files.isDirectory(path) && Files.isRegularFile(path.resolve(MARKER),LinkOption.NOFOLLOW_LINKS);
    }
}
