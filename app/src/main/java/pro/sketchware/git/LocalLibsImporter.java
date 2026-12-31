package pro.sketchware.git;

import android.os.Environment;

import com.android.tools.r8.CompilationMode;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.OutputMode;
import com.google.gson.Gson;

import org.cosmic.ide.dependency.resolver.api.Artifact;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import mod.agus.jcoderz.editor.manage.library.locallibrary.ManageLocalLibrary;
import mod.hey.studios.build.BuildSettings;
import mod.hey.studios.util.Helper;
import mod.jbk.build.BuiltInLibraries;
import mod.pranav.dependency.resolver.DependencyResolver;
import pro.sketchware.utility.FilePathUtil;
import pro.sketchware.utility.FileUtil;

/**
 * Handles importing local {@code libs/*.jar/*.aar}, {@code jniLibs/}, BOM {@code .pom} resolution,
 * custom Maven repository registration, and downloading Gradle Maven dependencies into
 * Sketchware Pro's {@code .sketchware/libs/local_libs/} via {@link DependencyResolver}.
 */
public final class LocalLibsImporter {

    private static final Gson GSON = new Gson();
    private static final List<String> DEFAULT_MAVEN_REPOS = Arrays.asList(
            "https://dl.google.com/dl/android/maven2",
            "https://repo.maven.apache.org/maven2",
            "https://jitpack.io"
    );

    /** Built-in library versions bundled with Sketchware Pro; skip only when project version <= bundled. */
    private static final Map<String, String> BUILT_IN_VERSIONS = new HashMap<>();

    static {
        BUILT_IN_VERSIONS.put("androidx.appcompat:appcompat", "1.7.1");
        BUILT_IN_VERSIONS.put("androidx.appcompat:appcompat-resources", "1.7.1");
        BUILT_IN_VERSIONS.put("androidx.core:core", "1.17.0");
        BUILT_IN_VERSIONS.put("androidx.core:core-ktx", "1.17.0");
        BUILT_IN_VERSIONS.put("androidx.activity:activity", "1.11.0");
        BUILT_IN_VERSIONS.put("androidx.fragment:fragment", "1.6.1");
        BUILT_IN_VERSIONS.put("androidx.constraintlayout:constraintlayout", "2.2.1");
        BUILT_IN_VERSIONS.put("androidx.coordinatorlayout:coordinatorlayout", "1.3.0");
        BUILT_IN_VERSIONS.put("androidx.recyclerview:recyclerview", "1.4.0");
        BUILT_IN_VERSIONS.put("androidx.cardview:cardview", "1.0.0");
        BUILT_IN_VERSIONS.put("androidx.drawerlayout:drawerlayout", "1.1.1");
        BUILT_IN_VERSIONS.put("androidx.viewpager:viewpager", "1.0.0");
        BUILT_IN_VERSIONS.put("androidx.viewpager2:viewpager2", "1.1.0");
        BUILT_IN_VERSIONS.put("androidx.swiperefreshlayout:swiperefreshlayout", "1.0.0");
        BUILT_IN_VERSIONS.put("com.google.android.material:material", "1.13.0");
        BUILT_IN_VERSIONS.put("com.google.code.gson:gson", "2.13.1");
        BUILT_IN_VERSIONS.put("com.github.bumptech.glide:glide", "5.0.4");
        BUILT_IN_VERSIONS.put("de.hdodenhof:circleimageview", "3.1.0");
    }

    private static final Set<String> SKIP_CONFIGS = new HashSet<>(Arrays.asList(
            "testImplementation",
            "androidTestImplementation",
            "debugImplementation",
            "kapt",
            "ksp",
            "annotationProcessor"
    ));

    public interface ProgressListener {
        void onProgress(String message);
    }

    public static final class ImportReport {
        public int jniFilesCopied;
        public int localJarsAarsImported;
        public int mavenReposAdded;
        public int bomsResolved;
        public int mavenDepsResolved;
        public int skippedBuiltIns;
        public int composeSkippedOffline;
        public int duplicatesRemoved;
        public boolean cancelledEarly;
        public final List<String> resolvedNames = new ArrayList<>();
        public final List<String> failedItems = new ArrayList<>();
    }

    private LocalLibsImporter() {
    }

    /**
     * Copies {@code jniLibs/<abi>/*.so} directories into {@code .sketchware/data/<scId>/files/native_libs/}.
     */
    public static int copyJniLibs(List<File> jniDirs, String scId) {
        if (jniDirs == null || jniDirs.isEmpty() || scId == null) return 0;
        File destRoot = new File(new FilePathUtil().getPathNativelibs(scId));
        int count = 0;
        for (File dir : jniDirs) {
            if (dir != null && dir.isDirectory()) {
                count += copyDirCounting(dir, destRoot);
            }
        }
        return count;
    }

    /**
     * Imports local {@code *.jar} and {@code *.aar} files from module {@code libs/} directories
     * into {@code .sketchware/libs/local_libs/}, runs D8 for {@code minSdk}, and enables them
     * in {@code .sketchware/data/<scId>/local_library}.
     */
    public static void importLocalLibFiles(
            List<File> libFiles,
            String scId,
            int minSdk,
            ImportReport report,
            ProgressListener listener
    ) {
        if (libFiles == null || libFiles.isEmpty()) return;
        File localLibsRoot = getLocalLibsRoot();
        localLibsRoot.mkdirs();

        Set<String> toEnable = new LinkedHashSet<>();
        Set<String> seenFiles = new HashSet<>();

        for (File libFile : libFiles) {
            if (libFile == null || !libFile.isFile()) continue;
            if (!seenFiles.add(libFile.getAbsolutePath())) continue;
            String rawName = libFile.getName();
            String lower = rawName.toLowerCase(Locale.US);
            if (!lower.endsWith(".jar") && !lower.endsWith(".aar")) continue;

            String baseName = rawName.substring(0, rawName.lastIndexOf('.'));
            String safeName = baseName.replaceAll("[^a-zA-Z0-9._-]", "_") + "-api" + minSdk;
            File outDir = new File(localLibsRoot, safeName);
            outDir.mkdirs();

            if (listener != null) {
                listener.onProgress("Importing local lib: " + rawName);
            }

            try {
                if (lower.endsWith(".aar")) {
                    unzipSafe(libFile, outDir);
                    File manifest = new File(outDir, "AndroidManifest.xml");
                    if (manifest.isFile()) {
                        String pkg = extractPackageFromManifest(FileUtil.readFile(manifest.getAbsolutePath()));
                        if (!pkg.isEmpty()) {
                            FileUtil.writeFile(new File(outDir, "config").getAbsolutePath(), pkg);
                        }
                    }
                } else {
                    copyFile(libFile, new File(outDir, "classes.jar"));
                }

                File classesJar = new File(outDir, "classes.jar");
                if (classesJar.isFile()) {
                    try {
                        runD8(classesJar.toPath(), minSdk, Collections.emptyList());
                    } catch (Exception d8Err) {
                        report.failedItems.add("D8 " + rawName + ": " + d8Err.getMessage());
                    }
                }
                toEnable.add(safeName);
                report.localJarsAarsImported++;
            } catch (Exception e) {
                report.failedItems.add(rawName + ": " + e.getMessage());
            }
        }

        if (!toEnable.isEmpty()) {
            enableLocalLibraries(scId, toEnable);
            report.resolvedNames.addAll(toEnable);
        }
    }

    /**
     * Registers custom Maven repos, resolves BOM versions from {@code .pom} files, and downloads
     * external Maven dependencies using {@link DependencyResolver}.
     */
    public static void resolveGradleDependencies(
            GradleProjectParser.ParsedProject project,
            List<GradleProjectParser.ModuleInfo> modules,
            String scId,
            int minSdk,
            ImportReport report,
            ProgressListener listener
    ) {
        resolveGradleDependencies(project, modules, scId, minSdk, false, null, report, listener);
    }

    public static void resolveGradleDependencies(
            GradleProjectParser.ParsedProject project,
            List<GradleProjectParser.ModuleInfo> modules,
            String scId,
            int minSdk,
            boolean skipComposeManaged,
            AtomicBoolean cancelFlag,
            ImportReport report,
            ProgressListener listener
    ) {
        if (project == null || modules == null || modules.isEmpty()) return;

        // 1. Register custom Maven repositories (HTTPS only)
        List<String> repoUrls = new ArrayList<>(DEFAULT_MAVEN_REPOS);
        int addedRepos = registerRepositories(project.mavenRepositories, repoUrls);
        report.mavenReposAdded += addedRepos;

        // 2. Collect BOMs and dependencies across all included modules
        List<GradleProjectParser.DependencyCoord> boms = new ArrayList<>();
        Set<String> seenBoms = new LinkedHashSet<>();
        Map<String, GradleProjectParser.DependencyCoord> depsByGa = new LinkedHashMap<>();
        for (GradleProjectParser.ModuleInfo m : modules) {
            for (GradleProjectParser.DependencyCoord b : m.boms) {
                if (b.hasResolvedVersion() && seenBoms.add(b.toNotation())) {
                    boms.add(b);
                }
            }
            for (GradleProjectParser.DependencyCoord d : m.dependencies) {
                if (SKIP_CONFIGS.contains(d.configuration)) continue;
                String ga = d.groupArtifact();
                GradleProjectParser.DependencyCoord existing = depsByGa.get(ga);
                if (existing == null || (!existing.hasResolvedVersion() && d.hasResolvedVersion())) {
                    depsByGa.put(ga, d);
                }
            }
        }

        // 3. Resolve BOM managed versions
        Map<String, String> bomManagedVersions = new HashMap<>();
        for (GradleProjectParser.DependencyCoord bom : boms) {
            if (cancelFlag != null && cancelFlag.get()) {
                report.cancelledEarly = true;
                break;
            }
            if (skipComposeManaged && "androidx.compose:compose-bom".equals(bom.groupArtifact())) {
                continue;
            }
            if (listener != null) listener.onProgress("Reading BOM: " + bom.toNotation());
            Map<String, String> managed = fetchBomManagedVersions(bom, repoUrls);
            if (!managed.isEmpty()) {
                report.bomsResolved++;
                for (Map.Entry<String, String> e : managed.entrySet()) {
                    bomManagedVersions.putIfAbsent(e.getKey(), e.getValue());
                }
            }
        }

        // 4. Download via existing DependencyResolver
        BuildSettings buildSettings = new BuildSettings(scId);
        Set<String> toEnable = new LinkedHashSet<>();
        int idx = 0;
        int total = depsByGa.size();

        for (GradleProjectParser.DependencyCoord d : depsByGa.values()) {
            idx++;
            if (cancelFlag != null && cancelFlag.get()) {
                report.cancelledEarly = true;
                break;
            }
            String ga = d.groupArtifact();
            String version = d.version;
            if ((version.isEmpty() || version.contains("$")) && bomManagedVersions.containsKey(ga)) {
                version = bomManagedVersions.get(ga);
            }
            if (shouldSkipBuiltIn(ga, version)) {
                report.skippedBuiltIns++;
                continue;
            }
            if (skipComposeManaged && isProvidedByComposePack(d.group, d.artifact)) {
                report.composeSkippedOffline++;
                continue;
            }
            if (version.isEmpty() || version.contains("$") || version.contains("+")) {
                report.failedItems.add(ga + " (unresolved version)");
                continue;
            }

            final int curIdx = idx;
            final String prefix = "Dependency " + curIdx + "/" + total + " (" + d.artifact + ":" + version + ")\n";
            if (listener != null) {
                listener.onProgress(prefix + "Resolving...");
            }

            try {
                final List<String> resolvedForDep = Collections.synchronizedList(new ArrayList<>());
                final String[] errorHolder = new String[1];
                final String rootDirName = d.artifact + "-v" + version + "-api" + minSdk;

                // Fast path: ONLY reuse cache if .deps manifest exists AND every transitive dir is present
                // (prevents missing transitive libs like MPChartLib when reusing MPChartCompose!)
                File cachedDir = new File(getLocalLibsRoot(), rootDirName);
                List<String> cachedDeps = readDepsManifest(cachedDir);
                if (cachedDir.isDirectory() && new File(cachedDir, "classes.dex").isFile() && cachedDeps != null) {
                    writeCoordTag(cachedDir, ga);
                    toEnable.add(rootDirName);
                    toEnable.addAll(cachedDeps);
                    report.mavenDepsResolved++;
                    continue;
                }

                DependencyResolver resolver = new DependencyResolver(
                        d.group,
                        d.artifact,
                        version,
                        false,
                        buildSettings,
                        minSdk
                );
                resolver.resolveDependency(new DependencyResolver.DependencyResolverCallback() {
                    @Override
                    public void onDownloadStart(Artifact artifact) {
                        if (listener != null) {
                            listener.onProgress(prefix + "Downloading " + artifact.getArtifactId() + "-" + artifact.getVersion() + "...");
                        }
                    }

                    @Override
                    public void onResolving(Artifact artifact, Artifact dependency) {
                        if (listener != null) {
                            listener.onProgress(prefix + "Resolving " + dependency.getArtifactId() + "...");
                        }
                    }

                    @Override
                    public void unzipping(Artifact artifact) {
                        if (listener != null) {
                            listener.onProgress(prefix + "Unzipping " + artifact.getArtifactId() + "...");
                        }
                    }

                    @Override
                    public void dexing(Artifact artifact) {
                        if (listener != null) {
                            listener.onProgress(prefix + "Dexing (D8) " + artifact.getArtifactId() + "...");
                        }
                    }

                    @Override
                    public void onTaskCompleted(List<String> artifacts) {
                        resolvedForDep.add(rootDirName);
                        if (artifacts != null) {
                            for (String name : artifacts) {
                                resolvedForDep.add(name);
                            }
                        }
                    }

                    @Override
                    public void onResolutionError(Exception error) {
                        errorHolder[0] = error != null ? error.getMessage() : "Resolution error";
                    }

                    @Override
                    public void onArtifactNotFound(Artifact artifact) {
                        errorHolder[0] = "Artifact not found";
                    }

                    @Override
                    public void dexingFailed(Artifact artifact, Exception e) {
                        report.failedItems.add("D8 " + artifact.getArtifactId() + ": " + e.getMessage());
                    }
                });

                if (errorHolder[0] != null) {
                    report.failedItems.add(ga + ":" + version + " — " + errorHolder[0]);
                } else {
                    if (new File(getLocalLibsRoot(), rootDirName).isDirectory()) {
                        writeCoordTag(cachedDir, ga);
                        resolvedForDep.add(rootDirName);
                        writeDepsManifest(cachedDir, resolvedForDep);
                    }
                    toEnable.addAll(resolvedForDep);
                    report.mavenDepsResolved++;
                }
            } catch (Exception e) {
                report.failedItems.add(ga + ":" + version + " — " + e.getMessage());
            }
        }

        if (!toEnable.isEmpty()) {
            enableLocalLibraries(scId, toEnable);
            report.resolvedNames.addAll(toEnable);
        }
        report.duplicatesRemoved = deduplicateProjectLocalLibraries(scId);
    }

    /**
     * Returns true if any module declares a Compose BOM newer than bundled {@code compose.zip}
     * ({@code 2024.12.00} / Compose 1.7.6 / Material3 1.3.1).
     */
    public static boolean hasNewerComposeBom(List<GradleProjectParser.ModuleInfo> modules) {
        if (modules == null) return false;
        for (GradleProjectParser.ModuleInfo m : modules) {
            for (GradleProjectParser.DependencyCoord b : m.boms) {
                if ("androidx.compose:compose-bom".equals(b.groupArtifact()) && b.hasResolvedVersion()) {
                    if (compareVersionsPreferStable(b.version, "2024.12.00") > 0) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean shouldSkipBuiltIn(String ga, String requestedVersion) {
        String bundled = BUILT_IN_VERSIONS.get(ga);
        if (bundled == null) return false;
        if (requestedVersion == null || requestedVersion.isEmpty()
                || requestedVersion.contains("$") || requestedVersion.contains("+")) {
            return true;
        }
        // Only skip when requested version <= bundled; download if project explicitly asks for a newer API
        return compareVersionsPreferStable(requestedVersion, bundled) <= 0;
    }

    private static void writeDepsManifest(File rootDir, List<String> resolvedDirs) {
        try {
            Set<String> unique = new LinkedHashSet<>(resolvedDirs);
            StringBuilder sb = new StringBuilder();
            for (String d : unique) {
                if (d != null && !d.isEmpty()) sb.append(d).append('\n');
            }
            FileUtil.writeFile(new File(rootDir, ".deps").getAbsolutePath(), sb.toString());
        } catch (Exception ignored) {
        }
    }

    private static List<String> readDepsManifest(File rootDir) {
        try {
            File depsFile = new File(rootDir, ".deps");
            if (!depsFile.isFile()) return null;
            String raw = FileUtil.readFile(depsFile.getAbsolutePath());
            List<String> out = new ArrayList<>();
            File root = getLocalLibsRoot();
            for (String line : raw.split("\n")) {
                String d = line.trim();
                if (d.isEmpty()) continue;
                File dir = new File(root, d);
                if (!dir.isDirectory()) return null; // Cache incomplete — re-resolve cleanly
                out.add(d);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isProvidedByComposePack(String group, String artifact) {
        if (group == null) return false;
        if (group.startsWith("androidx.compose.")) {
            // material3.adaptive is NOT in standard compose.zip, so allow downloading adaptive!*
            return !group.startsWith("androidx.compose.material3.adaptive");
        }
        return "androidx.activity".equals(group) && "activity-compose".equals(artifact);
    }

    private static void writeCoordTag(File libDir, String groupArtifact) {
        try {
            File tag = new File(libDir, ".coord");
            if (!tag.isFile()) {
                FileUtil.writeFile(tag.getAbsolutePath(), groupArtifact);
            }
        } catch (Exception ignored) {
        }
    }

    private static int registerRepositories(List<String> customUrls, List<String> outCombined) {
        if (customUrls == null || customUrls.isEmpty()) return 0;
        File reposFile = new File(Environment.getExternalStorageDirectory(), ".sketchware/libs/repositories.json");
        int added = 0;
        try {
            ArrayList<HashMap<String, Object>> configured = new ArrayList<>();
            if (reposFile.isFile()) {
                String json = FileUtil.readFile(reposFile.getAbsolutePath());
                ArrayList<HashMap<String, Object>> parsed = GSON.fromJson(json, Helper.TYPE_MAP_LIST);
                if (parsed != null) configured.addAll(parsed);
            }
            Set<String> existing = new HashSet<>();
            for (HashMap<String, Object> m : configured) {
                Object u = m.get("url");
                if (u != null) {
                    String norm = trimSlash(u.toString());
                    existing.add(norm);
                    if (!outCombined.contains(norm)) outCombined.add(norm);
                }
            }
            for (String rawUrl : customUrls) {
                if (rawUrl == null || !rawUrl.startsWith("https://")) continue;
                String norm = trimSlash(rawUrl);
                if (!outCombined.contains(norm)) outCombined.add(norm);
                if (existing.add(norm)) {
                    HashMap<String, Object> entry = new HashMap<>();
                    entry.put("url", norm);
                    entry.put("name", hostOf(norm));
                    configured.add(entry);
                    added++;
                }
            }
            if (added > 0) {
                File parent = reposFile.getParentFile();
                if (parent != null) parent.mkdirs();
                FileUtil.writeFile(reposFile.getAbsolutePath(), GSON.toJson(configured));
            }
        } catch (Exception ignored) {
        }
        return added;
    }

    private static Map<String, String> fetchBomManagedVersions(
            GradleProjectParser.DependencyCoord bom,
            List<String> repoUrls
    ) {
        String path = bom.group.replace('.', '/') + "/" + bom.artifact + "/" + bom.version
                + "/" + bom.artifact + "-" + bom.version + ".pom";
        for (String repo : repoUrls) {
            try {
                String pom = httpGetText(trimSlash(repo) + "/" + path);
                if (pom != null && pom.contains("<dependencyManagement>")) {
                    return parseBomPom(pom, bom.version);
                }
            } catch (Exception ignored) {
            }
        }
        return Collections.emptyMap();
    }

    private static Map<String, String> parseBomPom(String pomXml, String bomVersion) {
        Map<String, String> props = new HashMap<>();
        props.put("project.version", bomVersion);
        props.put("version", bomVersion);

        Matcher propsBlock = Pattern.compile("<properties>(.*?)</properties>", Pattern.DOTALL).matcher(pomXml);
        if (propsBlock.find()) {
            Matcher kv = Pattern.compile("<([a-zA-Z0-9._-]+)>([^<]+)</\\1>").matcher(propsBlock.group(1));
            while (kv.find()) {
                props.put(kv.group(1).trim(), kv.group(2).trim());
            }
        }

        Map<String, String> managed = new HashMap<>();
        Matcher dmBlock = Pattern.compile("<dependencyManagement>(.*?)</dependencyManagement>", Pattern.DOTALL).matcher(pomXml);
        if (!dmBlock.find()) return managed;

        Matcher depMatcher = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL).matcher(dmBlock.group(1));
        while (depMatcher.find()) {
            String dep = depMatcher.group(1);
            String g = xmlTag(dep, "groupId");
            String a = xmlTag(dep, "artifactId");
            String v = xmlTag(dep, "version");
            if (v.startsWith("${") && v.endsWith("}")) {
                String key = v.substring(2, v.length() - 1).trim();
                v = props.getOrDefault(key, "");
            }
            if (!g.isEmpty() && !a.isEmpty() && !v.isEmpty() && !v.contains("$")) {
                managed.put(g + ":" + a, v);
            }
        }
        return managed;
    }

    private static String xmlTag(String xml, String tag) {
        Matcher m = Pattern.compile("<" + tag + ">([^<]+)</" + tag + ">").matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String httpGetText(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "SketchwarePro-GradleImporter/1.0");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) return null;
        try (InputStream in = conn.getInputStream();
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void enableLocalLibraries(String scId, Set<String> libNames) {
        FilePathUtil fpu = new FilePathUtil();
        String configPath = fpu.getPathLocalLibrary(scId);
        ManageLocalLibrary mll = new ManageLocalLibrary(scId);
        ArrayList<HashMap<String, Object>> list = new ArrayList<>(mll.list);
        Set<String> existingNames = new HashSet<>();
        for (HashMap<String, Object> m : list) {
            Object n = m.get("name");
            if (n != null) existingNames.add(n.toString());
        }

        File root = getLocalLibsRoot();
        boolean changed = false;
        for (String name : libNames) {
            if (existingNames.contains(name)) continue;
            File libDir = new File(root, name);
            if (!libDir.isDirectory()) continue;
            File jar = new File(libDir, "classes.jar");
            File dex = new File(libDir, "classes.dex");
            if (!jar.isFile() && !dex.isFile()) continue;

            HashMap<String, Object> item = new HashMap<>();
            item.put("name", name);
            if (dex.isFile()) item.put("dexPath", dex.getAbsolutePath());
            if (jar.isFile()) item.put("jarPath", jar.getAbsolutePath());
            File res = new File(libDir, "res");
            if (res.isDirectory()) item.put("resPath", res.getAbsolutePath());
            File assets = new File(libDir, "assets");
            if (assets.isDirectory()) item.put("assetsPath", assets.getAbsolutePath());
            File pg = new File(libDir, "proguard.txt");
            if (pg.isFile()) item.put("pgRulesPath", pg.getAbsolutePath());
            File cfg = new File(libDir, "config");
            if (cfg.isFile()) item.put("packageName", FileUtil.readFile(cfg.getAbsolutePath()).trim());
            list.add(item);
            existingNames.add(name);
            changed = true;
        }
        if (changed) {
            File cfgFile = new File(configPath);
            if (cfgFile.getParentFile() != null) cfgFile.getParentFile().mkdirs();
            FileUtil.writeFile(configPath, GSON.toJson(list));
        }
    }

    /**
     * Deduplicates enabled local libraries in {@code local_library} by {@code group:artifact}
     * (from {@code .coord}) or {@code packageName::baseArtifact} so distinct libraries with the
     * same artifact name (e.g. {@code core}) never overwrite each other, while preferring stable
     * highest versions over alpha/beta/rc pre-releases.
     */
    public static int deduplicateProjectLocalLibraries(String scId) {
        try {
            FilePathUtil fpu = new FilePathUtil();
            String configPath = fpu.getPathLocalLibrary(scId);
            ManageLocalLibrary mll = new ManageLocalLibrary(scId);
            ArrayList<HashMap<String, Object>> list = new ArrayList<>(mll.list);
            if (list.size() <= 1) return 0;

            File root = getLocalLibsRoot();
            Map<String, HashMap<String, Object>> bestByKey = new LinkedHashMap<>();
            Map<String, String> bestVerByKey = new HashMap<>();
            int removed = 0;

            for (HashMap<String, Object> item : list) {
                Object nameObj = item.get("name");
                if (nameObj == null) continue;
                String name = nameObj.toString();

                // Extract base artifact name and version from "<artifact>-v<ver>-api<sdk>"
                Matcher m = Pattern.compile("^(.+?)-v([0-9][^\\s]*?)-api\\d+$").matcher(name);
                if (!m.matches()) {
                    // Non-standard name (e.g. bundled compose.zip folder) — keep as-is
                    bestByKey.put("raw::" + name, item);
                    continue;
                }
                String baseArtifact = m.group(1);
                String version = m.group(2);

                String key = null;
                File coordFile = new File(new File(root, name), ".coord");
                if (coordFile.isFile()) {
                    String coord = FileUtil.readFile(coordFile.getAbsolutePath()).trim();
                    if (!coord.isEmpty()) key = "coord::" + coord;
                }
                if (key == null) {
                    Object pkgObj = item.get("packageName");
                    String pkg = pkgObj != null ? pkgObj.toString().trim() : "";
                    key = pkg.isEmpty() ? "art::" + baseArtifact : "pkg::" + pkg + "::" + baseArtifact;
                }

                if (!bestByKey.containsKey(key)) {
                    bestByKey.put(key, item);
                    bestVerByKey.put(key, version);
                } else {
                    removed++;
                    String prevVer = bestVerByKey.get(key);
                    if (compareVersionsPreferStable(version, prevVer) > 0) {
                        bestByKey.put(key, item);
                        bestVerByKey.put(key, version);
                    }
                }
            }

            if (removed > 0) {
                File cfgFile = new File(configPath);
                if (cfgFile.getParentFile() != null) cfgFile.getParentFile().mkdirs();
                FileUtil.writeFile(configPath, GSON.toJson(new ArrayList<>(bestByKey.values())));
            }
            return removed;
        } catch (Exception e) {
            return 0;
        }
    }

    private static int compareVersionsPreferStable(String a, String b) {
        boolean aPre = isPreRelease(a);
        boolean bPre = isPreRelease(b);
        if (aPre != bPre) return aPre ? -1 : 1;

        List<Integer> aNums = extractNums(a);
        List<Integer> bNums = extractNums(b);
        int len = Math.max(aNums.size(), bNums.size());
        for (int i = 0; i < len; i++) {
            int av = i < aNums.size() ? aNums.get(i) : 0;
            int bv = i < bNums.size() ? bNums.get(i) : 0;
            if (av != bv) return Integer.compare(av, bv);
        }
        return a.compareTo(b);
    }

    private static boolean isPreRelease(String v) {
        String lower = v.toLowerCase(Locale.US);
        return lower.contains("alpha") || lower.contains("beta") || lower.contains("rc")
                || lower.contains("dev") || lower.contains("snapshot");
    }

    private static List<Integer> extractNums(String v) {
        List<Integer> nums = new ArrayList<>();
        Matcher m = Pattern.compile("\\d+").matcher(v);
        while (m.find()) {
            try {
                nums.add(Integer.parseInt(m.group()));
            } catch (NumberFormatException ignored) {
            }
        }
        return nums;
    }

    private static void runD8(Path jarFile, int minSdk, List<Path> classpath) throws Exception {
        List<Path> libJars = new ArrayList<>();
        File lambdaStubs = new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH, "core-lambda-stubs.jar");
        File androidJar = new File(BuiltInLibraries.EXTRACTED_COMPILE_ASSETS_PATH, "android.jar");
        if (lambdaStubs.isFile()) libJars.add(lambdaStubs.toPath());
        if (androidJar.isFile()) libJars.add(androidJar.toPath());
        if (libJars.isEmpty()) return;

        D8Command.Builder builder = D8Command.builder()
                .setIntermediate(true)
                .setMode(CompilationMode.RELEASE)
                .setMinApiLevel(Math.max(21, minSdk))
                .addProgramFiles(jarFile)
                .addLibraryFiles(libJars)
                .setOutput(jarFile.getParent(), OutputMode.DexIndexed);
        if (classpath != null && !classpath.isEmpty()) {
            builder.addClasspathFiles(classpath);
        }
        D8.run(builder.build());
    }

    private static File getLocalLibsRoot() {
        return new File(Environment.getExternalStorageDirectory(), ".sketchware/libs/local_libs");
    }

    private static void unzipSafe(File zipFile, File destDir) throws Exception {
        String canonicalBase = destDir.getCanonicalPath() + File.separator;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
            byte[] buf = new byte[16384];
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                if (name.isEmpty() || name.contains("..")) {
                    zis.closeEntry();
                    continue;
                }
                File out = new File(destDir, name);
                if (!out.getCanonicalPath().startsWith(canonicalBase)) {
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory()) {
                    out.mkdirs();
                } else {
                    if (out.getParentFile() != null) out.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                    }
                }
                zis.closeEntry();
            }
        }
    }

    private static String extractPackageFromManifest(String xml) {
        if (xml == null) return "";
        Matcher m = Pattern.compile("<manifest[^>]*package\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1).trim() : "";
    }

    private static int copyDirCounting(File src, File dst) {
        if (!src.isDirectory()) return 0;
        if (!dst.exists()) dst.mkdirs();
        File[] children = src.listFiles();
        if (children == null) return 0;
        int count = 0;
        for (File c : children) {
            if (c.isDirectory()) {
                count += copyDirCounting(c, new File(dst, c.getName()));
            } else {
                try {
                    copyFile(c, new File(dst, c.getName()));
                    count++;
                } catch (Exception ignored) {
                }
            }
        }
        return count;
    }

    private static void copyFile(File src, File dst) throws Exception {
        if (dst.getParentFile() != null) dst.getParentFile().mkdirs();
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String hostOf(String url) {
        try {
            return new URL(url).getHost();
        } catch (Exception e) {
            return "Custom Maven";
        }
    }
}
