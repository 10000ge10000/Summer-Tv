package com.github.tvbox.osc.server;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import fi.iki.elonen.NanoHTTPD;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class RemoteServerTest {

    @Test
    public void resolvesNormalPathWithinRoot() throws Exception {
        Path rootPath = Files.createTempDirectory("yiwantv-root");
        try {
            File resolved = RemoteServer.resolveWithin(rootPath.toFile(), "nested/file.txt");
            assertEquals(rootPath.resolve("nested/file.txt").toFile().getCanonicalPath(), resolved.getCanonicalPath());
        } finally {
            deleteRecursively(rootPath);
        }
    }

    @Test
    public void rejectsParentTraversalVariants() throws Exception {
        Path rootPath = Files.createTempDirectory("yiwantv-root");
        try {
            String[] escaped = {"../outside.txt", "nested/../../outside.txt", "./../outside.txt", "a\\b", "a\0b"};
            for (String relative : escaped) {
                assertThrows(IOException.class, () -> RemoteServer.resolveWithin(rootPath.toFile(), relative));
            }
            assertThrows(IOException.class, () -> RemoteServer.resolveWithin(rootPath.toFile(), null));
        } finally {
            deleteRecursively(rootPath);
        }
    }

    @Test
    public void validatesSafeFileNames() {
        assertTrue(RemoteServer.isSafeFileName("config.json"));
        assertTrue(RemoteServer.isSafeFileName("测试目录_1"));

        String[] badNames = {null, "", "   ", ".", "..", "../a", "a/b", "a\\b", "a..b", "foo\0bar"};
        for (String bad : badNames) {
            assertFalse("should reject: " + bad, RemoteServer.isSafeFileName(bad));
        }
    }

    @Test
    public void resolveChildFileCoversUploadAndNewFolder() throws Exception {
        Path rootPath = Files.createTempDirectory("yiwantv-root");
        try {
            File normal = RemoteServer.resolveChildFile(rootPath.toFile(), "sub/dir", "demo.txt");
            assertEquals(rootPath.resolve("sub/dir/demo.txt").toFile().getCanonicalPath(), normal.getCanonicalPath());

            File atRoot = RemoteServer.resolveChildFile(rootPath.toFile(), "", "demo.txt");
            assertEquals(rootPath.resolve("demo.txt").toFile().getCanonicalPath(), atRoot.getCanonicalPath());

            assertThrows(IllegalArgumentException.class,
                    () -> RemoteServer.resolveChildFile(rootPath.toFile(), "sub", "../evil.txt"));
            assertThrows(IllegalArgumentException.class,
                    () -> RemoteServer.resolveChildFile(rootPath.toFile(), "sub", "dir/evil.txt"));
            assertThrows(IllegalArgumentException.class,
                    () -> RemoteServer.resolveChildFile(rootPath.toFile(), "sub", "dir\\evil.txt"));
            assertThrows(IOException.class,
                    () -> RemoteServer.resolveChildFile(rootPath.toFile(), "../../etc", "passwd"));
        } finally {
            deleteRecursively(rootPath);
        }
    }

    @Test
    public void resolveDeletablePathForbidsRootAndEscape() throws Exception {
        Path rootPath = Files.createTempDirectory("yiwantv-root");
        try {
            File normal = RemoteServer.resolveDeletablePath(rootPath.toFile(), "sub/item.txt");
            assertEquals(rootPath.resolve("sub/item.txt").toFile().getCanonicalPath(), normal.getCanonicalPath());

            assertThrows(IllegalArgumentException.class,
                    () -> RemoteServer.resolveDeletablePath(rootPath.toFile(), null));
            assertThrows(IllegalArgumentException.class,
                    () -> RemoteServer.resolveDeletablePath(rootPath.toFile(), ""));
            assertThrows(SecurityException.class,
                    () -> RemoteServer.resolveDeletablePath(rootPath.toFile(), "."));
            assertThrows(SecurityException.class,
                    () -> RemoteServer.resolveDeletablePath(rootPath.toFile(), "/"));
            assertThrows(SecurityException.class,
                    () -> RemoteServer.resolveDeletablePath(rootPath.toFile(), "sub/.."));
            assertThrows(IOException.class,
                    () -> RemoteServer.resolveDeletablePath(rootPath.toFile(), "../outside"));
        } finally {
            deleteRecursively(rootPath);
        }
    }

    @Test
    public void unzipSkipsDotFileAndTraversalEntries() throws Throwable {
        Path rootPath = Files.createTempDirectory("yiwantv-unzip");
        try {
            File destDir = rootPath.resolve("dest").toFile();
            assertTrue(destDir.mkdirs());
            File zipFile = rootPath.resolve("malicious.zip").toFile();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
                // 非目录条目 "."：不能删除或覆写 destDir
                zos.putNextEntry(new ZipEntry("."));
                zos.write("overwrite-dir".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                // 路径穿越条目
                zos.putNextEntry(new ZipEntry("../escaped.txt"));
                zos.write("evil".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                // 正常子目录文件
                zos.putNextEntry(new ZipEntry("ok/hello.txt"));
                zos.write("hello".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }

            RemoteServer server = new RemoteServer(0, null);
            server.unzip(zipFile, destDir.getCanonicalPath());

            assertTrue("destDir must remain a directory", destDir.isDirectory());
            assertFalse("escaped entry must not exist outside destDir", rootPath.resolve("escaped.txt").toFile().exists());
            File okFile = new File(destDir, "ok/hello.txt");
            assertTrue("normal entry should be extracted", okFile.isFile());
            assertEquals("hello", new String(Files.readAllBytes(okFile.toPath()), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(rootPath);
        }
    }

    @Test
    public void inputRequestProcessRejectsDisabledCustomSourceActionsAndHandlesNullParams() {
        RemoteServer server = new RemoteServer(0, null);
        AtomicBoolean apiCalled = new AtomicBoolean(false);
        AtomicBoolean liveCalled = new AtomicBoolean(false);
        server.setDataReceiver(new DataReceiver() {
            @Override public void onTextReceived(String text) {}
            @Override public void onApiReceived(String url) { apiCalled.set(true); }
            @Override public void onLiveReceived(String url) { liveCalled.set(true); }
            @Override public void onEpgReceived(String url) {}
            @Override public void onProxysReceived(String url) {}
            @Override public void onPushReceived(String url) {}
            @Override public void onMirrorReceived(String id, String sourceKey) {}
        });

        InputRequestProcess process = new InputRequestProcess(server);

        Map<String, String> apiParams = new HashMap<>();
        apiParams.put("do", "api");
        apiParams.put("url", "https://example.com/custom.json");
        NanoHTTPD.Response apiResp = process.doResponse(null, "/action", apiParams, null);
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, apiResp.getStatus());
        assertFalse(apiCalled.get());

        Map<String, String> liveParams = new HashMap<>();
        liveParams.put("do", "live");
        liveParams.put("url", "https://example.com/live.m3u");
        NanoHTTPD.Response liveResp = process.doResponse(null, "/action", liveParams, null);
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, liveResp.getStatus());
        assertFalse(liveCalled.get());

        // 缺少必需参数时不得抛 NullPointerException
        Map<String, String> searchMissingWord = new HashMap<>();
        searchMissingWord.put("do", "search");
        NanoHTTPD.Response searchResp = process.doResponse(null, "/action", searchMissingWord, null);
        assertEquals(NanoHTTPD.Response.Status.OK, searchResp.getStatus());

        Map<String, String> mirrorMissingParams = new HashMap<>();
        mirrorMissingParams.put("do", "mirror");
        NanoHTTPD.Response mirrorResp = process.doResponse(null, "/action", mirrorMissingParams, null);
        assertEquals(NanoHTTPD.Response.Status.BAD_REQUEST, mirrorResp.getStatus());
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }
}
