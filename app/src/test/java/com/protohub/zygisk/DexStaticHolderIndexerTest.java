package com.protohub.zygisk;

import com.protohub.zygisk.bridge.HostClientRegistry;
import com.protohub.zygisk.capture.CaptureRecord;
import com.protohub.zygisk.capture.CaptureRecordProcessor;
import com.protohub.zygisk.probe.TrafficProbePlugin;
import com.protohub.zygisk.runtime.AppRuntimeContext;
import com.protohub.zygisk.runtime.DexStaticHolderIndexer;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DexStaticHolderIndexerTest {

    // ---- Minimal spec-compliant synthetic DEX builder for offline JUnit tests ----

    private static final class SyntheticDexBuilder {
        private final List<String> strings = new ArrayList<>();
        private final Map<String, Integer> stringIndex = new LinkedHashMap<>();
        private final List<Integer> typeStringIndices = new ArrayList<>();
        private final Map<String, Integer> typeIndex = new LinkedHashMap<>();
        private final List<int[]> fields = new ArrayList<>(); // [classTypeIdx, fieldTypeIdx, nameStrIdx]
        private final List<ClassEntry> classes = new ArrayList<>();

        private static final class ClassEntry {
            final int classTypeIdx;
            final List<Integer> staticFieldIds = new ArrayList<>();
            final List<Integer> instanceFieldIds = new ArrayList<>();

            ClassEntry(int classTypeIdx) {
                this.classTypeIdx = classTypeIdx;
            }
        }

        int internString(String s) {
            Integer existing = stringIndex.get(s);
            if (existing != null) return existing;
            int idx = strings.size();
            strings.add(s);
            stringIndex.put(s, idx);
            return idx;
        }

        int internType(String descriptor) {
            Integer existing = typeIndex.get(descriptor);
            if (existing != null) return existing;
            int strIdx = internString(descriptor);
            int idx = typeStringIndices.size();
            typeStringIndices.add(strIdx);
            typeIndex.put(descriptor, idx);
            return idx;
        }

        ClassEntry addClass(String descriptor) {
            ClassEntry ce = new ClassEntry(internType(descriptor));
            classes.add(ce);
            return ce;
        }

        void addStaticField(ClassEntry owner, String fieldTypeDesc, String fieldName) {
            int fIdx = fields.size();
            fields.add(new int[]{owner.classTypeIdx, internType(fieldTypeDesc), internString(fieldName)});
            owner.staticFieldIds.add(fIdx);
        }

        void addInstanceField(ClassEntry owner, String fieldTypeDesc, String fieldName) {
            int fIdx = fields.size();
            fields.add(new int[]{owner.classTypeIdx, internType(fieldTypeDesc), internString(fieldName)});
            owner.instanceFieldIds.add(fIdx);
        }

        byte[] build() {
            int headerSize = 112;
            int stringIdsOff = headerSize;
            int typeIdsOff = stringIdsOff + strings.size() * 4;
            int fieldIdsOff = typeIdsOff + typeStringIndices.size() * 4;
            int classDefsOff = fieldIdsOff + fields.size() * 8;
            int dataStart = classDefsOff + classes.size() * 32;

            ByteArrayOutputStream data = new ByteArrayOutputStream();
            int[] stringDataOffsets = new int[strings.size()];
            for (int i = 0; i < strings.size(); i++) {
                stringDataOffsets[i] = dataStart + data.size();
                String s = strings.get(i);
                writeUleb128(data, s.length());
                writeMutf8(data, s);
                data.write(0);
            }

            int[] classDataOffsets = new int[classes.size()];
            for (int i = 0; i < classes.size(); i++) {
                ClassEntry ce = classes.get(i);
                if (ce.staticFieldIds.isEmpty() && ce.instanceFieldIds.isEmpty()) {
                    classDataOffsets[i] = 0;
                    continue;
                }
                classDataOffsets[i] = dataStart + data.size();
                Collections.sort(ce.staticFieldIds);
                Collections.sort(ce.instanceFieldIds);
                writeUleb128(data, ce.staticFieldIds.size());
                writeUleb128(data, ce.instanceFieldIds.size());
                writeUleb128(data, 0); // direct methods
                writeUleb128(data, 0); // virtual methods
                int prev = 0;
                for (int fid : ce.staticFieldIds) {
                    writeUleb128(data, fid - prev);
                    writeUleb128(data, 0x0009); // public static
                    prev = fid;
                }
                prev = 0;
                for (int fid : ce.instanceFieldIds) {
                    writeUleb128(data, fid - prev);
                    writeUleb128(data, 0x0002); // private
                    prev = fid;
                }
            }

            byte[] dataBytes = data.toByteArray();
            int fileSize = dataStart + dataBytes.length;
            byte[] out = new byte[fileSize];

            // Magic "dex\n035\0"
            byte[] magic = "dex\n035\0".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(magic, 0, out, 0, 8);
            putIntLE(out, 32, fileSize);
            putIntLE(out, 36, headerSize);
            putIntLE(out, 40, 0x12345678);
            putIntLE(out, 56, strings.size());
            putIntLE(out, 60, stringIdsOff);
            putIntLE(out, 64, typeStringIndices.size());
            putIntLE(out, 68, typeIdsOff);
            putIntLE(out, 80, fields.size());
            putIntLE(out, 84, fieldIdsOff);
            putIntLE(out, 96, classes.size());
            putIntLE(out, 100, classDefsOff);

            for (int i = 0; i < strings.size(); i++) {
                putIntLE(out, stringIdsOff + i * 4, stringDataOffsets[i]);
            }
            for (int i = 0; i < typeStringIndices.size(); i++) {
                putIntLE(out, typeIdsOff + i * 4, typeStringIndices.get(i));
            }
            for (int i = 0; i < fields.size(); i++) {
                int[] f = fields.get(i);
                int off = fieldIdsOff + i * 8;
                putShortLE(out, off, f[0]);
                putShortLE(out, off + 2, f[1]);
                putIntLE(out, off + 4, f[2]);
            }
            for (int i = 0; i < classes.size(); i++) {
                ClassEntry ce = classes.get(i);
                int off = classDefsOff + i * 32;
                putIntLE(out, off, ce.classTypeIdx);
                putIntLE(out, off + 24, classDataOffsets[i]);
            }
            System.arraycopy(dataBytes, 0, out, dataStart, dataBytes.length);
            return out;
        }

        private static void putIntLE(byte[] b, int off, int v) {
            b[off] = (byte) (v & 0xFF);
            b[off + 1] = (byte) ((v >>> 8) & 0xFF);
            b[off + 2] = (byte) ((v >>> 16) & 0xFF);
            b[off + 3] = (byte) ((v >>> 24) & 0xFF);
        }

        private static void putShortLE(byte[] b, int off, int v) {
            b[off] = (byte) (v & 0xFF);
            b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        }

        private static void writeUleb128(ByteArrayOutputStream out, int val) {
            int remaining = val >>> 7;
            while (remaining != 0) {
                out.write((val & 0x7F) | 0x80);
                val = remaining;
                remaining >>>= 7;
            }
            out.write(val & 0x7F);
        }

        private static void writeMutf8(ByteArrayOutputStream out, String s) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != 0 && c < 0x80) {
                    out.write(c);
                } else if (c < 0x800) {
                    out.write(0xC0 | ((c >> 6) & 0x1F));
                    out.write(0x80 | (c & 0x3F));
                } else {
                    out.write(0xE0 | ((c >> 12) & 0x0F));
                    out.write(0x80 | ((c >> 6) & 0x3F));
                    out.write(0x80 | (c & 0x3F));
                }
            }
        }
    }

    @Test
    public void parseDexBytesFindsDirectStaticObfuscatedUnicodeAndSelfSingletonHolders() {
        SyntheticDexBuilder dex = new SyntheticDexBuilder();

        // 1. Standard OkHttpClient static holder (like p7e.i.v in XHS)
        SyntheticDexBuilder.ClassEntry p7e = dex.addClass("Lp7e/i;");
        dex.addStaticField(p7e, "Lokhttp3/OkHttpClient;", "v");

        // 2. Call.Factory static holder (like pzd.c.s in XHS)
        SyntheticDexBuilder.ClassEntry pzd = dex.addClass("Lpzd/c;");
        dex.addStaticField(pzd, "Lokhttp3/Call$Factory;", "s");

        // 3. R8-obfuscated OkHttpClient class (Lx/a;) + static holder (Lx/b;.inst)
        SyntheticDexBuilder.ClassEntry obfClient = dex.addClass("Lx/a;");
        dex.addInstanceField(obfClient, "Ljavax/net/ssl/SSLSocketFactory;", "a");
        dex.addInstanceField(obfClient, "Ljavax/net/ssl/HostnameVerifier;", "b");
        dex.addInstanceField(obfClient, "Ljava/net/ProxySelector;", "c");
        dex.addInstanceField(obfClient, "Ljava/util/List;", "d");
        dex.addInstanceField(obfClient, "Ljava/util/List;", "e");

        SyntheticDexBuilder.ClassEntry obfHolder = dex.addClass("Lx/b;");
        dex.addStaticField(obfHolder, "Lx/a;", "inst");

        // 4. Classic self-singleton holder (DataManager.sInstance + instance Retrofit)
        SyntheticDexBuilder.ClassEntry dm = dex.addClass("Lcom/demo/DataManager;");
        dex.addStaticField(dm, "Lcom/demo/DataManager;", "sInstance");
        dex.addInstanceField(dm, "Lretrofit2/Retrofit;", "retrofit");

        // 5. Default-package & Unicode-obfuscated holder classes (like Coolapk unpacked DEX: Ldw;, Lᛱᛱᛴᛶᲇ;)
        SyntheticDexBuilder.ClassEntry dwHolder = dex.addClass("Ldw;");
        dex.addStaticField(dwHolder, "Lokhttp3/OkHttpClient;", "\u16f1\u16f2\u16f5\u16f1\u16f1");

        SyntheticDexBuilder.ClassEntry uniHolder = dex.addClass("L\u16f1\u16f1\u16f4\u16f6\u1c87;");
        dex.addStaticField(uniHolder, "Lokhttp3/OkHttpClient;", "a");

        // 6. ByteDance Retrofit2 static holder
        SyntheticDexBuilder.ClassEntry ttnetHolder = dex.addClass("Lcom/demo/TtnetHolder;");
        dex.addStaticField(ttnetHolder, "Lcom/bytedance/retrofit2/Retrofit;", "sRetrofit");

        // 7. Unrelated class that must NOT be indexed
        SyntheticDexBuilder.ClassEntry unrelated = dex.addClass("Lcom/demo/UiHelper;");
        dex.addStaticField(unrelated, "Ljava/lang/String;", "TAG");

        assertEquals("dw", DexStaticHolderIndexer.descriptorToClassName("Ldw;"));
        assertEquals("\u16f1\u16f1\u16f4\u16f6\u1c87",
                DexStaticHolderIndexer.descriptorToClassName("L\u16f1\u16f1\u16f4\u16f6\u1c87;"));

        DexStaticHolderIndexer.DexScanOutcome outcome = DexStaticHolderIndexer.parseDexBytes(dex.build());
        assertTrue(outcome.discoveredTargetDescriptors.contains("Lx/a;"));
        assertTrue(outcome.directStaticHolders.contains("p7e.i"));
        assertTrue(outcome.directStaticHolders.contains("pzd.c"));
        assertTrue(outcome.directStaticHolders.contains("x.b"));
        assertTrue(outcome.directStaticHolders.contains("dw"));
        assertTrue(outcome.directStaticHolders.contains("\u16f1\u16f1\u16f4\u16f6\u1c87"));
        assertTrue(outcome.directStaticHolders.contains("com.demo.TtnetHolder"));
        assertTrue(outcome.selfSingletonHolders.contains("com.demo.DataManager"));
        assertFalse(outcome.allHoldersPrioritized().contains("com.demo.UiHelper"));
    }

    @Test
    public void parseMapsLineFiltersAnonDexAndOnDiskDataDexCleanly() {
        // Real Coolapk-like 18 MiB [anon:dalvik-DEX ...] mapping
        DexStaticHolderIndexer.MapsRegion anonDex = DexStaticHolderIndexer.parseMapsLine(
                "76f7cf0000-76f8e78000 r--p 00000000 00:00 0                              [anon:dalvik-DEX data]"
        );
        assertTrue(anonDex != null && anonDex.isAnonDex);
        assertFalse(anonDex.isOnDiskDataDex);
        assertEquals(0x76f7cf0000L, anonDex.startAddr);

        // memfd mapping (512 KiB)
        DexStaticHolderIndexer.MapsRegion memfdDex = DexStaticHolderIndexer.parseMapsLine(
                "70000000-70080000 r--p 00000000 00:01 1234 /memfd:unpacked (deleted)"
        );
        assertTrue(memfdDex != null && memfdDex.isAnonDex);

        // On-disk /data/ unpacked DEX
        DexStaticHolderIndexer.MapsRegion diskDex = DexStaticHolderIndexer.parseMapsLine(
                "71000000-71100000 r--p 00000000 fd:00 99 /data/user/0/com.coolapk.market/code_cache/main.dex"
        );
        assertTrue(diskDex != null && diskDex.isOnDiskDataDex);
        assertFalse(diskDex.isAnonDex);

        // Exclusions: jit-cache, .so, /system/, webview, /data/adb/, undersized (<64KiB), oversized (>32MiB)
        String[] ignoredLines = {
                "72000000-72100000 r-xp 00000000 00:00 0 [anon:dalvik-jit-code-cache]",
                "73000000-73200000 r-xp 00000000 fd:00 1 /data/app/com.coolapk.market/lib/arm64/libwrapper.so",
                "74000000-74200000 r--p 00000000 fd:00 2 /system/framework/framework.jar",
                "75000000-75200000 r--p 00000000 fd:00 3 /data/app/com.google.android.webview/base.apk",
                "76000000-76200000 r--p 00000000 fd:00 4 /data/adb/modules/protohub_zygisk/dex/classes.dex",
                "77000000-77001000 r--p 00000000 00:00 0 [anon:dalvik-DEX small]",
                "78000000-7b000000 r--p 00000000 00:00 0 [anon:dalvik-DEX huge]",
        };
        for (String line : ignoredLines) {
            DexStaticHolderIndexer.MapsRegion r = DexStaticHolderIndexer.parseMapsLine(line);
            assertTrue("Should not match anonDex, unnamedAnon, or diskDex: " + line,
                    r == null || (!r.isAnonDex && !r.isOnDiskDataDex && !r.isUnnamedAnon));
        }
    }

    @Test
    public void parseMapsLineAcceptsUnnamedAnonRegionsInRangeAndRejectsOutOfRange() {
        // Real 8.3 MiB unnamed rw-p anonymous mapping (e.g. unpacked DEX without mapping name)
        DexStaticHolderIndexer.MapsRegion unnamedMain = DexStaticHolderIndexer.parseMapsLine(
                "76e2409000-76e2c4a000 rw-p 00000000 00:00 0"
        );
        assertNotNull(unnamedMain);
        assertTrue(unnamedMain.isUnnamedAnon);
        assertEquals(DexStaticHolderIndexer.MapsRegion.KIND_UNNAMED_ANON, unnamedMain.kind);
        assertFalse(unnamedMain.isAnonDex);
        assertFalse(unnamedMain.isOnDiskDataDex);
        assertEquals(0x76e2409000L, unnamedMain.startAddr);

        // Exact lower boundary (256 KiB) with trailing spaces and r--p permissions
        DexStaticHolderIndexer.MapsRegion unnamedMin = DexStaticHolderIndexer.parseMapsLine(
                "7600000000-7600040000 r--p 00000000 00:00 0   "
        );
        assertNotNull(unnamedMin);
        assertTrue(unnamedMin.isUnnamedAnon);

        // Exact upper boundary (32 MiB)
        DexStaticHolderIndexer.MapsRegion unnamedMax = DexStaticHolderIndexer.parseMapsLine(
                "7600000000-7602000000 rw-p 00000000 00:00 0"
        );
        assertNotNull(unnamedMax);
        assertTrue(unnamedMax.isUnnamedAnon);

        // Below 256 KiB must be rejected
        DexStaticHolderIndexer.MapsRegion tooSmall = DexStaticHolderIndexer.parseMapsLine(
                "7600000000-760003f000 rw-p 00000000 00:00 0"
        );
        assertTrue(tooSmall == null || !tooSmall.isUnnamedAnon);

        // Above 32 MiB must be rejected
        DexStaticHolderIndexer.MapsRegion tooLarge = DexStaticHolderIndexer.parseMapsLine(
                "7600000000-7602100000 rw-p 00000000 00:00 0"
        );
        assertTrue(tooLarge == null || !tooLarge.isUnnamedAnon);

        // Non-readable unnamed mapping must be rejected
        assertNull(DexStaticHolderIndexer.parseMapsLine(
                "7600000000-7600800000 ---p 00000000 00:00 0"
        ));
    }

    @Test
    public void probeAndReconstructDexHeaderSupportsStandardStrippedPrefixAndErasedMagic() {
        SyntheticDexBuilder dex = new SyntheticDexBuilder();

        // Instance holder (HttpClientFactory) + nested $SingletonHolder static wrapper
        SyntheticDexBuilder.ClassEntry factory = dex.addClass("Lcom/coolapk/market/network/HttpClientFactory;");
        dex.addInstanceField(factory, "Lokhttp3/OkHttpClient;", "httpClient");
        dex.addInstanceField(factory, "Ljava/util/Map;", "httpClients");

        SyntheticDexBuilder.ClassEntry holder =
                dex.addClass("Lcom/coolapk/market/network/HttpClientFactory$SingletonHolder;");
        dex.addStaticField(holder, "Lcom/coolapk/market/network/HttpClientFactory;", "INSTANCE");

        // Direct static holder in the same DEX
        SyntheticDexBuilder.ClassEntry direct = dex.addClass("Lcom/coolapk/market/network/AVMDLHttpExcutor;");
        dex.addStaticField(direct, "Lokhttp3/OkHttpClient;", "sClient");

        byte[] standardDex = dex.build();
        // Set version to "037\0" to mirror real-device ART DEX version
        standardDex[4] = '0';
        standardDex[5] = '3';
        standardDex[6] = '7';
        standardDex[7] = 0;

        // Layout 1: Standard DEX header at offset 0
        DexStaticHolderIndexer.DexHeaderProbe p1 =
                DexStaticHolderIndexer.probeDexHeader(standardDex, standardDex.length);
        assertNotNull(p1);
        assertEquals(DexStaticHolderIndexer.DexHeaderProbe.LAYOUT_STANDARD, p1.layout);
        assertEquals(standardDex.length, p1.fileSize);
        assertEquals(standardDex.length, p1.rawReadBytes);
        byte[] recon1 = DexStaticHolderIndexer.reconstructDexBytes(standardDex, p1);
        assertArrayEquals(standardDex, recon1);
        DexStaticHolderIndexer.DexScanOutcome o1 = DexStaticHolderIndexer.parseDexBytes(recon1);
        assertTrue(o1.oneHopStaticHolders.contains("com.coolapk.market.network.HttpClientFactory$SingletonHolder"));
        assertTrue(o1.directStaticHolders.contains("com.coolapk.market.network.AVMDLHttpExcutor"));

        // Layout 2: 4-byte stripped "dex\n" prefix ("037\0" at offset 0)
        byte[] strippedDex = Arrays.copyOfRange(standardDex, 4, standardDex.length);
        DexStaticHolderIndexer.DexHeaderProbe p2 =
                DexStaticHolderIndexer.probeDexHeader(strippedDex, strippedDex.length);
        assertNotNull(p2);
        assertEquals(DexStaticHolderIndexer.DexHeaderProbe.LAYOUT_STRIPPED_PREFIX_4, p2.layout);
        assertEquals(standardDex.length, p2.fileSize);
        assertEquals(standardDex.length - 4, p2.rawReadBytes);
        byte[] recon2 = DexStaticHolderIndexer.reconstructDexBytes(strippedDex, p2);
        assertArrayEquals(standardDex, recon2);
        DexStaticHolderIndexer.DexScanOutcome o2 = DexStaticHolderIndexer.parseDexBytes(recon2);
        assertTrue(o2.oneHopStaticHolders.contains("com.coolapk.market.network.HttpClientFactory$SingletonHolder"));
        assertTrue(o2.directStaticHolders.contains("com.coolapk.market.network.AVMDLHttpExcutor"));

        // Layout 2 also supports DEX 040/041 versions
        byte[] strippedDex041 = Arrays.copyOf(strippedDex, strippedDex.length);
        strippedDex041[0] = '0';
        strippedDex041[1] = '4';
        strippedDex041[2] = '1';
        strippedDex041[3] = 0;
        DexStaticHolderIndexer.DexHeaderProbe p2v41 =
                DexStaticHolderIndexer.probeDexHeader(strippedDex041, strippedDex041.length);
        assertNotNull(p2v41);
        assertEquals(DexStaticHolderIndexer.DexHeaderProbe.LAYOUT_STRIPPED_PREFIX_4, p2v41.layout);

        // Layout 3: Erased/zeroed 8-byte magic in-place at offset 0
        byte[] erasedDex = Arrays.copyOf(standardDex, standardDex.length);
        Arrays.fill(erasedDex, 0, 8, (byte) 0);
        DexStaticHolderIndexer.DexHeaderProbe p3 =
                DexStaticHolderIndexer.probeDexHeader(erasedDex, erasedDex.length);
        assertNotNull(p3);
        assertEquals(DexStaticHolderIndexer.DexHeaderProbe.LAYOUT_ERASED_MAGIC, p3.layout);
        assertEquals(standardDex.length, p3.fileSize);
        byte[] recon3 = DexStaticHolderIndexer.reconstructDexBytes(erasedDex, p3);
        assertNotNull(recon3);
        DexStaticHolderIndexer.DexScanOutcome o3 = DexStaticHolderIndexer.parseDexBytes(recon3);
        assertTrue(o3.oneHopStaticHolders.contains("com.coolapk.market.network.HttpClientFactory$SingletonHolder"));
        assertTrue(o3.directStaticHolders.contains("com.coolapk.market.network.AVMDLHttpExcutor"));

        // Non-DEX random/zero bytes must be rejected
        assertNull(DexStaticHolderIndexer.probeDexHeader(new byte[256], 256));
    }

    @Test
    public void parseDexBytesExcludesBuilderAndAddressFromObfuscatedClientTargets() {
        SyntheticDexBuilder dex = new SyntheticDexBuilder();

        // Excluded builder/value classes that share JDK TLS/Net + List field signatures
        String[] excludedDescs = {
                "Lx/RealClient$Builder;",
                "Lx/CustomClientBuilder;",
                "Lokhttp3/Address;"
        };
        for (String desc : excludedDescs) {
            SyntheticDexBuilder.ClassEntry cls = dex.addClass(desc);
            dex.addInstanceField(cls, "Ljavax/net/ssl/SSLSocketFactory;", "a");
            dex.addInstanceField(cls, "Ljavax/net/ssl/HostnameVerifier;", "b");
            dex.addInstanceField(cls, "Ljava/net/ProxySelector;", "c");
            dex.addInstanceField(cls, "Ljava/util/List;", "d");
            dex.addInstanceField(cls, "Ljava/util/List;", "e");
        }

        SyntheticDexBuilder.ClassEntry builderHolder = dex.addClass("Lx/BuilderHolder;");
        dex.addStaticField(builderHolder, "Lx/RealClient$Builder;", "b");

        // Actual obfuscated client class must still be discovered
        SyntheticDexBuilder.ClassEntry realClient = dex.addClass("Lx/RealClient;");
        dex.addInstanceField(realClient, "Ljavax/net/ssl/SSLSocketFactory;", "a");
        dex.addInstanceField(realClient, "Ljavax/net/ssl/HostnameVerifier;", "b");
        dex.addInstanceField(realClient, "Ljava/net/ProxySelector;", "c");
        dex.addInstanceField(realClient, "Ljava/util/List;", "d");
        dex.addInstanceField(realClient, "Ljava/util/List;", "e");

        SyntheticDexBuilder.ClassEntry clientHolder = dex.addClass("Lx/ClientHolder;");
        dex.addStaticField(clientHolder, "Lx/RealClient;", "c");

        DexStaticHolderIndexer.DexScanOutcome outcome = DexStaticHolderIndexer.parseDexBytes(dex.build());
        assertTrue(outcome.discoveredTargetDescriptors.contains("Lx/RealClient;"));
        assertFalse(outcome.discoveredTargetDescriptors.contains("Lx/RealClient$Builder;"));
        assertFalse(outcome.discoveredTargetDescriptors.contains("Lx/CustomClientBuilder;"));
        assertFalse(outcome.discoveredTargetDescriptors.contains("Lokhttp3/Address;"));
        assertTrue(outcome.directStaticHolders.contains("x.ClientHolder"));
        assertFalse(outcome.directStaticHolders.contains("x.BuilderHolder"));
    }

    @Test
    public void extractPathsFromClassLoaderToStringParsesApkAndDexEntriesWithoutHiddenApis() {
        String clStr = "dalvik.system.PathClassLoader[DexPathList["
                + "[zip file \"/data/app/~~abc/com.coolapk.market/base.apk\", "
                + "dex file \"/data/user/0/com.coolapk.market/app_dex/unpacked.dex\", "
                + "zip file \"/system/framework/org.apache.http.legacy.jar\"], "
                + "nativeLibraryDirectories=[/data/app/lib/arm64]]]";
        List<String> paths = DexStaticHolderIndexer.extractPathsFromClassLoaderToString(clStr);
        assertEquals(3, paths.size());
        assertEquals("/data/app/~~abc/com.coolapk.market/base.apk", paths.get(0));
        assertEquals("/data/user/0/com.coolapk.market/app_dex/unpacked.dex", paths.get(1));
        assertEquals("/system/framework/org.apache.http.legacy.jar", paths.get(2));
    }

    @Test
    public void parseDexBytesHandlesMalformedOrTruncatedBytesGracefully() {
        DexStaticHolderIndexer.DexScanOutcome empty1 = DexStaticHolderIndexer.parseDexBytes(null);
        assertTrue(empty1.allHoldersPrioritized().isEmpty());

        DexStaticHolderIndexer.DexScanOutcome empty2 = DexStaticHolderIndexer.parseDexBytes(new byte[]{1, 2, 3, 4});
        assertTrue(empty2.allHoldersPrioritized().isEmpty());
    }

    // Standalone static holder NOT referenced by Application or Activity
    public static final class StandaloneStaticOkHttpHolder {
        @SuppressWarnings("unused")
        public static NetworkProbesTest.ObfOkHttpClient CLIENT;
    }

    // Must never be loaded/initialized when absent from findLoadedClass table
    public static final class NeverLoadedSentinel {
        static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
        static {
            INITIALIZED.set(true);
        }
    }

    @Test
    public void trafficProbePluginDiscoversUnreferencedStaticHolderViaDexIndexerWithoutLoadingUnloadedClasses() throws Exception {
        List<CaptureRecord> captured = new ArrayList<>();
        NetworkProbesTest.ObfResponseBody liveBody = new NetworkProbesTest.ObfResponseBody(
                "application/json", "{\"notes\":[{\"id\":1}]}"
        );
        NetworkProbesTest.ObfResponse scripted = new NetworkProbesTest.ObfResponse(
                200,
                new NetworkProbesTest.ObfHeaders("Content-Type", "application/json"),
                liveBody
        );
        NetworkProbesTest.ObfOkHttpClient client = new NetworkProbesTest.ObfOkHttpClient(scripted);
        StandaloneStaticOkHttpHolder.CLIENT = client;

        try {
            TrafficProbePlugin plugin = new TrafficProbePlugin(
                    Collections.singleton("com.xingin.xhs"),
                    captured::add,
                    CaptureRecordProcessor.PASSTHROUGH,
                    new long[0]
            );
            // Simulate findLoadedClass returning ONLY already-loaded classes (never loading NeverLoadedSentinel)
            String loadedHolderName = StandaloneStaticOkHttpHolder.class.getName();
            String unloadedName = "com.protohub.zygisk.DexStaticHolderIndexerTest$NeverLoadedSentinel";
            DexStaticHolderIndexer.ClassLookup lookup = (cl, name) ->
                    loadedHolderName.equals(name) ? StandaloneStaticOkHttpHolder.class : null;

            DexStaticHolderIndexer.CollectionResult directRes = DexStaticHolderIndexer.collectLoadedStaticRoots(
                    java.util.Arrays.asList(loadedHolderName, unloadedName),
                    Collections.singleton(getClass().getClassLoader()),
                    lookup,
                    "apk-dex"
            );
            assertEquals(2, directRes.candidateHolders);
            assertEquals(1, directRes.loadedHolders);
            assertEquals(1, directRes.liveRoots);

            plugin.getDexIndexer().addCandidateHolderClass(loadedHolderName);
            plugin.getDexIndexer().addCandidateHolderClass(unloadedName);
            plugin.getDexIndexer().setClassLookup(lookup);

            // Application is null (zero Application/Activity references to StandaloneStaticOkHttpHolder!)
            AppRuntimeContext ctx = new AppRuntimeContext(
                    null, getClass().getClassLoader(), "com.xingin.xhs", "com.xingin.xhs"
            );
            plugin.onAttach(ctx);

            assertEquals(1, plugin.getClientRegistry().countAlive(HostClientRegistry.ClientType.OKHTTP));

            client.a(new NetworkProbesTest.ObfRequest(
                    "GET",
                    "https://edith.xiaohongshu.com/api/sns/v1/homefeed?cursor=1",
                    new NetworkProbesTest.ObfHeaders("X-Sign", "demo"),
                    null
            )).a();

            assertEquals(1, captured.size());
            assertEquals("GET edith.xiaohongshu.com/api/sns/v1/homefeed", captured.get(0).endpointKey);
            assertFalse(liveBody.consumed.get());
            plugin.onDetach();
        } finally {
            StandaloneStaticOkHttpHolder.CLIENT = null;
        }
    }
}
