package dev.comfyfluffy.caustica.ngx;

import net.neoforged.fml.jarcontents.JarContents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

final class NgxRuntimeTest {
    private static final Predicate<String> LINUX_FEATURE =
            name -> name.startsWith("libnvidia-ngx-dlssd.so") || name.startsWith("libnvidia-ngx-dlssg.so");

    @Test
    void bundledFeatureLibraryNamesFindsVersionedSosInPackagedJar(@TempDir Path tempDir) throws IOException {
        Path jarPath = tempDir.resolve("caustica-test.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jarPath))) {
            addEntry(out, "caustica/natives/linux-x64/libngxshim.so");
            addEntry(out, "caustica/natives/linux-x64/libnvidia-ngx-dlssd.so.310.9.1");
            addEntry(out, "caustica/natives/linux-x64/libnvidia-ngx-dlssg.so.310.9.1");
            addEntry(out, "caustica/natives/linux-x64/nested/libnvidia-ngx-dlssd.so.999");
            addEntry(out, "caustica/natives/windows-x64/nvngx_dlssd.dll");
        }

        try (JarContents contents = JarContents.ofPath(jarPath)) {
            List<String> found = NgxRuntime.bundledFeatureLibraryNames(contents, "linux-x64", LINUX_FEATURE);
            assertEquals(Set.of("libnvidia-ngx-dlssd.so.310.9.1", "libnvidia-ngx-dlssg.so.310.9.1"),
                    Set.copyOf(found));
        }
    }

    @Test
    void bundledFeatureLibraryNamesFindsVersionedSosInDevDirectory(@TempDir Path tempDir) throws IOException {
        Path linuxDir = tempDir.resolve("caustica/natives/linux-x64");
        Path nestedDir = linuxDir.resolve("nested");
        Files.createDirectories(nestedDir);
        Files.writeString(linuxDir.resolve("libngxshim.so"), "shim");
        Files.writeString(linuxDir.resolve("libnvidia-ngx-dlssd.so.310.9.1"), "dlssd");
        Files.writeString(linuxDir.resolve("libnvidia-ngx-dlssg.so.310.9.1"), "dlssg");
        Files.writeString(nestedDir.resolve("libnvidia-ngx-dlssd.so.999"), "ignored");

        try (JarContents contents = JarContents.ofPath(tempDir)) {
            List<String> found = NgxRuntime.bundledFeatureLibraryNames(contents, "linux-x64", LINUX_FEATURE);
            assertEquals(Set.of("libnvidia-ngx-dlssd.so.310.9.1", "libnvidia-ngx-dlssg.so.310.9.1"),
                    Set.copyOf(found));
        }
    }

    @Test
    void libraryIsNullWhenUninitializedAndFailureCodesDetected() {
        assertNull(NgxRuntime.INSTANCE.library());
        assertFalse(NgxRuntime.ngxFailed(1));
        assertTrue(NgxRuntime.ngxFailed(0xBAD00001));
        assertTrue(NgxRuntime.ngxFailed(-1));
    }

    private static void addEntry(JarOutputStream out, String name) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(new byte[] { 1, 2, 3 });
        out.closeEntry();
    }
}
