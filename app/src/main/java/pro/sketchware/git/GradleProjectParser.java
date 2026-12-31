package pro.sketchware.git;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight static parser for Android Studio Gradle projects (Groovy & Kotlin DSL).
 * <p>
 * Parses:
 * <ul>
 *     <li>{@code gradle/libs.versions.toml} ({@code [versions]}, {@code [libraries]}, {@code [bundles]})</li>
 *     <li>{@code gradle.properties}</li>
 *     <li>{@code settings.gradle(.kts)} ({@code include}, {@code projectDir}, custom Maven repositories)</li>
 *     <li>Root and module {@code build.gradle(.kts)} ({@code ext}/{@code val}/{@code def}, {@code namespace},
 *         {@code applicationId}, SDK/version fields, {@code productFlavors}, {@code buildTypes},
 *         {@code dependencies}, {@code platform(...)} BOMs, {@code project(":lib")} edges, and local JAR/AAR refs)</li>
 * </ul>
 * Pure Java (no Android framework dependency) so it can be unit-tested on the JVM.
 */
public final class GradleProjectParser {

    private GradleProjectParser() {
    }

    public static final class DependencyCoord {
        public final String configuration;
        public final String group;
        public final String artifact;
        public final String version; // may be empty if governed by a BOM
        public final boolean isBom;

        public DependencyCoord(String configuration, String group, String artifact, String version, boolean isBom) {
            this.configuration = configuration != null ? configuration : "implementation";
            this.group = group != null ? group.trim() : "";
            this.artifact = artifact != null ? artifact.trim() : "";
            this.version = version != null ? version.trim() : "";
            this.isBom = isBom;
        }

        public String groupArtifact() {
            return group + ":" + artifact;
        }

        public String toNotation() {
            return version.isEmpty() ? groupArtifact() : group + ":" + artifact + ":" + version;
        }

        public boolean hasResolvedVersion() {
            return !version.isEmpty() && !version.contains("$") && !version.contains("+");
        }

        @Override
        public String toString() {
            return (isBom ? "platform(" : "") + toNotation() + (isBom ? ")" : "");
        }
    }

    public static final class BuildConfigField {
        public final String type;
        public final String name;
        public final String value;

        public BuildConfigField(String type, String name, String value) {
            this.type = type != null ? type.trim() : "String";
            this.name = name != null ? name.trim() : "";
            this.value = value != null ? value.trim() : "";
        }

        @Override
        public String toString() {
            return type + " " + name + " = " + value;
        }
    }

    public static final class ModuleInfo {
        public final String path; // e.g. ":app", ":core:ui"
        public final File dir;
        public final File srcMain;
        public final String gradleText;
        public final boolean isApp;
        public final boolean isLibrary;
        public final boolean usesKotlin;
        public final boolean usesCompose;
        public final boolean hasBuildConfig;
        public final String namespace;
        public final String applicationId;
        public final String minSdk;
        public final String targetSdk;
        public final String compileSdk;
        public final String versionCode;
        public final String versionName;
        public final String javaVersion;
        public final List<String> productFlavors;
        public final List<String> buildTypes;
        public final List<String> projectDependencies; // e.g. ":core"
        public final List<DependencyCoord> dependencies;
        public final List<DependencyCoord> boms;
        public final List<BuildConfigField> buildConfigFields;
        public final List<String> kotlinOptIns;
        public final List<File> localLibFiles; // *.jar, *.aar in module/libs/
        public final List<File> jniLibDirs; // src/main/jniLibs etc.

        ModuleInfo(
                String path,
                File dir,
                File srcMain,
                String gradleText,
                boolean isApp,
                boolean isLibrary,
                boolean usesKotlin,
                boolean usesCompose,
                boolean hasBuildConfig,
                String namespace,
                String applicationId,
                String minSdk,
                String targetSdk,
                String compileSdk,
                String versionCode,
                String versionName,
                String javaVersion,
                List<String> productFlavors,
                List<String> buildTypes,
                List<String> projectDependencies,
                List<DependencyCoord> dependencies,
                List<DependencyCoord> boms,
                List<BuildConfigField> buildConfigFields,
                List<String> kotlinOptIns,
                List<File> localLibFiles,
                List<File> jniLibDirs
        ) {
            this.path = path;
            this.dir = dir;
            this.srcMain = srcMain;
            this.gradleText = gradleText;
            this.isApp = isApp;
            this.isLibrary = isLibrary;
            this.usesKotlin = usesKotlin;
            this.usesCompose = usesCompose;
            this.hasBuildConfig = hasBuildConfig;
            this.namespace = namespace;
            this.applicationId = applicationId;
            this.minSdk = minSdk;
            this.targetSdk = targetSdk;
            this.compileSdk = compileSdk;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.javaVersion = javaVersion;
            this.productFlavors = productFlavors;
            this.buildTypes = buildTypes;
            this.projectDependencies = projectDependencies;
            this.dependencies = dependencies;
            this.boms = boms;
            this.buildConfigFields = buildConfigFields;
            this.kotlinOptIns = kotlinOptIns;
            this.localLibFiles = localLibFiles;
            this.jniLibDirs = jniLibDirs;
        }

        public String displayName() {
            String kind = isApp ? "app" : (isLibrary ? "lib" : "module");
            return path + " (" + kind + ")";
        }
    }

    public static final class VersionCatalog {
        public final Map<String, String> versions = new LinkedHashMap<>();
        public final Map<String, DependencyCoord> libraries = new LinkedHashMap<>();
        public final Map<String, List<String>> bundles = new LinkedHashMap<>();
    }

    public static final class ParsedProject {
        public final File rootDir;
        public final Map<String, String> properties;
        public final VersionCatalog catalog;
        public final List<String> mavenRepositories;
        public final Map<String, ModuleInfo> modules;
        public final List<ModuleInfo> appModules;
        public final List<String> warnings;

        ParsedProject(
                File rootDir,
                Map<String, String> properties,
                VersionCatalog catalog,
                List<String> mavenRepositories,
                Map<String, ModuleInfo> modules,
                List<ModuleInfo> appModules,
                List<String> warnings
        ) {
            this.rootDir = rootDir;
            this.properties = properties;
            this.catalog = catalog;
            this.mavenRepositories = mavenRepositories;
            this.modules = modules;
            this.appModules = appModules;
            this.warnings = warnings;
        }

        /**
         * Returns the selected app module followed by all transitively referenced local modules
         * in dependency-first order (libraries before app).
         */
        public List<ModuleInfo> collectModuleClosure(ModuleInfo appModule) {
            List<ModuleInfo> ordered = new ArrayList<>();
            Set<String> visited = new LinkedHashSet<>();
            collectRecursive(appModule, ordered, visited);
            return ordered;
        }

        private void collectRecursive(ModuleInfo module, List<ModuleInfo> ordered, Set<String> visited) {
            if (module == null || !visited.add(module.path)) return;
            for (String depPath : module.projectDependencies) {
                ModuleInfo dep = modules.get(depPath);
                if (dep != null) {
                    collectRecursive(dep, ordered, visited);
                } else {
                    // Try matching by tail name (e.g. ":lib" matching ":modules:lib")
                    for (ModuleInfo candidate : modules.values()) {
                        if (candidate.path.equalsIgnoreCase(depPath)) {
                            collectRecursive(candidate, ordered, visited);
                            break;
                        }
                    }
                }
            }
            ordered.add(module);
        }
    }

    /**
     * Locates the effective Gradle project root inside an extracted zip directory
     * (handles GitHub zipball wrapper directories like {@code repo-main/}).
     */
    public static File findProjectRoot(File extractedDir) {
        if (looksLikeProjectRoot(extractedDir)) return extractedDir;
        File[] children = extractedDir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory() && looksLikeProjectRoot(c)) {
                    return c;
                }
            }
            // Check 2 levels deep if wrapped twice
            for (File c : children) {
                if (!c.isDirectory()) continue;
                File[] grand = c.listFiles();
                if (grand != null) {
                    for (File g : grand) {
                        if (g.isDirectory() && looksLikeProjectRoot(g)) {
                            return g;
                        }
                    }
                }
            }
        }
        return extractedDir;
    }

    private static boolean looksLikeProjectRoot(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        return new File(dir, "settings.gradle").isFile()
                || new File(dir, "settings.gradle.kts").isFile()
                || new File(dir, "build.gradle").isFile()
                || new File(dir, "build.gradle.kts").isFile()
                || new File(dir, "app/src/main").isDirectory()
                || new File(dir, "src/main").isDirectory();
    }

    public static ParsedProject parse(File rawRoot) {
        File rootDir = findProjectRoot(rawRoot);
        List<String> warnings = new ArrayList<>();

        // 1. gradle.properties
        Map<String, String> vars = new LinkedHashMap<>();
        File propsFile = new File(rootDir, "gradle.properties");
        if (propsFile.isFile()) {
            parseProperties(readText(propsFile), vars);
        }

        // 2. Root build.gradle(.kts) variables & repositories
        String rootGradle = readGradleFile(rootDir);
        extractVariables(rootGradle, vars);

        // 3. gradle/libs.versions.toml
        VersionCatalog catalog = new VersionCatalog();
        File tomlFile = new File(rootDir, "gradle/libs.versions.toml");
        if (tomlFile.isFile()) {
            parseVersionCatalog(readText(tomlFile), catalog);
        }

        // 4. settings.gradle(.kts): module includes, custom projectDir, maven repos
        String settingsText = readSettingsFile(rootDir);
        Set<String> mavenRepos = new LinkedHashSet<>();
        extractMavenRepositories(settingsText, mavenRepos);
        extractMavenRepositories(rootGradle, mavenRepos);

        Map<String, File> moduleDirs = parseIncludedModules(rootDir, settingsText);
        if (moduleDirs.isEmpty()) {
            // Fallback discovery if settings.gradle is missing or uses dynamic loops
            discoverModulesFallback(rootDir, moduleDirs);
        }

        // 5. Parse each module
        Map<String, ModuleInfo> modules = new LinkedHashMap<>();
        List<ModuleInfo> appModules = new ArrayList<>();
        for (Map.Entry<String, File> entry : moduleDirs.entrySet()) {
            String modPath = entry.getKey();
            File modDir = entry.getValue();
            if (!modDir.isDirectory()) {
                warnings.add("Module directory not found: " + modPath + " (" + modDir.getName() + ")");
                continue;
            }
            ModuleInfo info = parseModule(modPath, modDir, vars, catalog, mavenRepos);
            if (info != null) {
                modules.put(modPath, info);
                if (info.isApp) {
                    appModules.add(info);
                }
            }
        }

        // If no module explicitly declared com.android.application, pick any with src/main/AndroidManifest.xml
        if (appModules.isEmpty()) {
            for (ModuleInfo m : modules.values()) {
                if (m.srcMain != null && new File(m.srcMain, "AndroidManifest.xml").isFile()) {
                    appModules.add(m);
                }
            }
        }

        return new ParsedProject(
                rootDir,
                Collections.unmodifiableMap(vars),
                catalog,
                new ArrayList<>(mavenRepos),
                modules,
                appModules,
                warnings
        );
    }

    /**
     * Collects source sets (main + selected flavor + selected buildType + combined variant)
     * in Android Gradle override priority order (lowest -> highest).
     */
    public static List<File> collectSourceSets(ModuleInfo module, String flavor, String buildType) {
        List<File> sets = new ArrayList<>();
        if (module == null || module.dir == null) return sets;
        File srcRoot = new File(module.dir, "src");
        if (!srcRoot.isDirectory()) return sets;

        addIfDir(sets, new File(srcRoot, "main"));
        if (flavor != null && !flavor.isEmpty()) {
            addIfDir(sets, new File(srcRoot, flavor));
        }
        if (buildType != null && !buildType.isEmpty()) {
            addIfDir(sets, new File(srcRoot, buildType));
        }
        if (flavor != null && !flavor.isEmpty() && buildType != null && !buildType.isEmpty()) {
            String cap = buildType.substring(0, 1).toUpperCase(Locale.US) + buildType.substring(1);
            addIfDir(sets, new File(srcRoot, flavor + cap));
        }
        return sets;
    }

    private static void addIfDir(List<File> list, File dir) {
        if (dir.isDirectory()) list.add(dir);
    }

    private static ModuleInfo parseModule(
            String modPath,
            File modDir,
            Map<String, String> rootVars,
            VersionCatalog catalog,
            Set<String> mavenRepos
    ) {
        String gradleText = readGradleFile(modDir);
        extractMavenRepositories(gradleText, mavenRepos);

        File srcMain = new File(modDir, "src/main");
        if (!srcMain.isDirectory() && gradleText.isEmpty()) {
            return null;
        }

        Map<String, String> localVars = new LinkedHashMap<>(rootVars);
        extractVariables(gradleText, localVars);

        String stripped = stripComments(gradleText);

        boolean isApp = Pattern.compile("(?:com\\.android\\.application|alias\\s*\\(\\s*libs\\.plugins\\.android\\.application\\s*\\)|libs\\.plugins\\.androidApplication)").matcher(stripped).find();
        boolean isLibrary = Pattern.compile("(?:com\\.android\\.library|alias\\s*\\(\\s*libs\\.plugins\\.android\\.library\\s*\\)|libs\\.plugins\\.androidLibrary)").matcher(stripped).find();
        boolean usesKotlin = Pattern.compile("(?:kotlin\\.android|kotlin-android|org\\.jetbrains\\.kotlin\\.android|libs\\.plugins\\.kotlin\\.android|libs\\.plugins\\.jetbrains\\.kotlin\\.android)").matcher(stripped).find();
        boolean usesCompose = Pattern.compile("(?:compose\\s*(?:=|\\s)\\s*true|kotlin\\.plugin\\.compose|androidx\\.compose\\.)").matcher(stripped).find();

        String namespace = resolveField(stripped, "namespace", localVars, catalog);
        String applicationId = resolveField(stripped, "applicationId", localVars, catalog);
        String minSdk = resolveSdkField(stripped, "minSdk(?:Version)?", localVars, catalog);
        String targetSdk = resolveSdkField(stripped, "targetSdk(?:Version)?", localVars, catalog);
        String compileSdk = resolveSdkField(stripped, "compileSdk(?:Version)?", localVars, catalog);
        if (compileSdk.isEmpty()) {
            // AGP 9 DSL: compileSdk { version = release(37) { minorApiLevel = 2 } }
            compileSdk = matchGroup(stripped, "\\bcompileSdk\\s*\\{[^}]*\\brelease\\s*\\(\\s*(\\d+)\\s*\\)");
        }
        String versionCode = resolveSdkField(stripped, "versionCode", localVars, catalog);
        String versionName = resolveField(stripped, "versionName", localVars, catalog);

        boolean hasBuildConfig = Pattern.compile("\\bbuildConfig\\s*(?:=|\\s)\\s*true\\b").matcher(stripped).find();
        List<BuildConfigField> buildConfigFields = parseBuildConfigFields(stripped, namespace, localVars, catalog);
        if (!buildConfigFields.isEmpty()) hasBuildConfig = true;
        List<String> kotlinOptIns = parseKotlinOptIns(stripped);

        // Also check AndroidManifest.xml fallback
        File manifest = new File(srcMain, "AndroidManifest.xml");
        if (manifest.isFile()) {
            String mText = readText(manifest);
            if (namespace.isEmpty()) {
                namespace = matchGroup(mText, "package\\s*=\\s*[\"']([^\"']+)[\"']");
            }
            if (applicationId.isEmpty() && !namespace.isEmpty()) {
                applicationId = namespace;
            }
            if (minSdk.isEmpty()) {
                minSdk = matchGroup(mText, "android:minSdkVersion\\s*=\\s*[\"'](\\d+)[\"']");
            }
            if (targetSdk.isEmpty()) {
                targetSdk = matchGroup(mText, "android:targetSdkVersion\\s*=\\s*[\"'](\\d+)[\"']");
            }
        }
        if (applicationId.isEmpty()) applicationId = namespace;
        if (namespace.isEmpty()) namespace = applicationId;

        List<String> productFlavors = extractBlockNames(stripped, "productFlavors");
        List<String> buildTypes = extractBlockNames(stripped, "buildTypes");

        List<String> projectDeps = new ArrayList<>();
        List<DependencyCoord> deps = new ArrayList<>();
        List<DependencyCoord> boms = new ArrayList<>();
        parseDependencies(stripped, localVars, catalog, projectDeps, deps, boms);

        // Collect local JAR/AAR files in module/libs/
        List<File> localLibFiles = new ArrayList<>();
        File libsDir = new File(modDir, "libs");
        if (libsDir.isDirectory()) {
            collectLocalLibFiles(libsDir, localLibFiles);
        }

        // Collect jniLibs dirs
        List<File> jniDirs = new ArrayList<>();
        File mainJni = new File(srcMain, "jniLibs");
        if (mainJni.isDirectory()) jniDirs.add(mainJni);
        File modJni = new File(modDir, "jniLibs");
        if (modJni.isDirectory()) jniDirs.add(modJni);

        // Fallback Kotlin detection if .kt files exist under src/main/
        if (!usesKotlin && srcMain.isDirectory()) {
            usesKotlin = hasExtension(new File(srcMain, "java"), ".kt")
                    || hasExtension(new File(srcMain, "kotlin"), ".kt");
        }

        // Reject unevaluated Kotlin/Groovy expressions such as "ciVersionName ?: defaultVersionName"
        if (looksLikeExpression(versionName)) {
            versionName = "";
        }

        String javaVersion = resolveJavaVersion(stripped, usesKotlin || usesCompose);

        return new ModuleInfo(
                modPath,
                modDir,
                srcMain.isDirectory() ? srcMain : null,
                gradleText,
                isApp,
                isLibrary,
                usesKotlin,
                usesCompose,
                hasBuildConfig,
                namespace,
                applicationId,
                minSdk,
                targetSdk,
                compileSdk,
                versionCode,
                versionName,
                javaVersion,
                productFlavors,
                buildTypes,
                projectDeps,
                deps,
                boms,
                buildConfigFields,
                kotlinOptIns,
                localLibFiles,
                jniDirs
        );
    }

    private static void parseDependencies(
            String strippedGradle,
            Map<String, String> vars,
            VersionCatalog catalog,
            List<String> projectDeps,
            List<DependencyCoord> deps,
            List<DependencyCoord> boms
    ) {
        List<String> depBlocks = extractBlocks(strippedGradle, "dependencies");
        if (depBlocks.isEmpty()) return;

        Pattern cfgLine = Pattern.compile(
                "(?m)^\\s*(implementation|api|compileOnly|runtimeOnly|coreLibraryDesugaring)\\s*(?:\\((.+)\\)|(.+))$"
        );
        Pattern projectCall = Pattern.compile("project\\s*\\(\\s*(?:path\\s*=\\s*)?[\"'](:[^\"']+)[\"']\\s*\\)");
        Pattern platformCall = Pattern.compile("(?:enforcedPlatform|platform)\\s*\\(([^)]+)\\)");
        Pattern mapStyle = Pattern.compile("group\\s*[:=]\\s*[\"']([^\"']+)[\"']\\s*,\\s*name\\s*[:=]\\s*[\"']([^\"']+)[\"'](?:\\s*,\\s*version\\s*[:=]\\s*[\"']([^\"']+)[\"'])?");
        Pattern stringCoord = Pattern.compile("[\"']([^\"':\\s]+):([^\"':\\s]+)(?::([^\"'\\s]*))?[\"']");
        Pattern catalogRef = Pattern.compile("\\blibs\\.([a-zA-Z0-9_.]+)");

        Set<String> seenDeps = new LinkedHashSet<>();
        Set<String> seenBoms = new LinkedHashSet<>();
        Pattern bomVarDecl = Pattern.compile("(?m)^\\s*(?:def|val|var)\\s+([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*(?:enforcedPlatform|platform)\\s*\\(\\s*[\"']([^\"':\\s]+):([^\"':\\s]+):([^\"'\\s]+)[\"']\\s*\\)");

        for (String block : depBlocks) {
            // Collect local BOM variables: def composeBom = platform('androidx.compose:compose-bom:2026.12.00')
            Map<String, DependencyCoord> bomVars = new LinkedHashMap<>();
            Matcher bvm = bomVarDecl.matcher(block);
            while (bvm.find()) {
                String g = interpolate(bvm.group(2), vars, catalog);
                String a = interpolate(bvm.group(3), vars, catalog);
                String v = interpolate(bvm.group(4), vars, catalog);
                bomVars.put(bvm.group(1), new DependencyCoord("implementation", g, a, v, true));
            }

            // Track multi-line braces minimally per statement
            Matcher m = cfgLine.matcher(block);
            while (m.find()) {
                String cfg = m.group(1);
                String expr = (m.group(2) != null ? m.group(2) : m.group(3)).trim();
                if (expr.contains("fileTree") || expr.startsWith("files(") || expr.startsWith("files ")) {
                    continue;
                }

                // 0. Variable reference to a previously declared platform(...) BOM
                if (bomVars.containsKey(expr)) {
                    DependencyCoord b = bomVars.get(expr);
                    addCoord(cfg, b.group, b.artifact, b.version, true, deps, boms, seenDeps, seenBoms);
                    continue;
                }

                // 1. project(":module")
                Matcher pm = projectCall.matcher(expr);
                if (pm.find()) {
                    String proj = pm.group(1);
                    if (!projectDeps.contains(proj)) projectDeps.add(proj);
                    continue;
                }

                // 2. platform(...) BOM
                boolean isBom = false;
                String innerExpr = expr;
                Matcher bm = platformCall.matcher(expr);
                if (bm.find()) {
                    isBom = true;
                    innerExpr = bm.group(1).trim();
                }

                // 3. String coordinate "group:artifact[:version]"
                Matcher sm = stringCoord.matcher(innerExpr);
                if (sm.find()) {
                    String g = interpolate(sm.group(1), vars, catalog);
                    String a = interpolate(sm.group(2), vars, catalog);
                    String v = sm.group(3) != null ? interpolate(sm.group(3), vars, catalog) : "";
                    addCoord(cfg, g, a, v, isBom, deps, boms, seenDeps, seenBoms);
                    continue;
                }

                // 4. Map style (group: '...', name: '...', version: '...')
                Matcher mm = mapStyle.matcher(innerExpr);
                if (mm.find()) {
                    String g = interpolate(mm.group(1), vars, catalog);
                    String a = interpolate(mm.group(2), vars, catalog);
                    String v = mm.group(3) != null ? interpolate(mm.group(3), vars, catalog) : "";
                    addCoord(cfg, g, a, v, isBom, deps, boms, seenDeps, seenBoms);
                    continue;
                }

                // 5. Version catalog alias (libs.foo.bar / libs.bundles.baz)
                Matcher cm = catalogRef.matcher(innerExpr);
                if (cm.find()) {
                    String rawAlias = cm.group(1);
                    if (rawAlias.startsWith("bundles.")) {
                        String bundleKey = normalizeCatalogKey(rawAlias.substring("bundles.".length()));
                        List<String> members = catalog.bundles.get(bundleKey);
                        if (members != null) {
                            for (String libKey : members) {
                                DependencyCoord dc = catalog.libraries.get(normalizeCatalogKey(libKey));
                                if (dc != null) {
                                    addCoord(cfg, dc.group, dc.artifact, dc.version, false, deps, boms, seenDeps, seenBoms);
                                }
                            }
                        }
                    } else {
                        // Strip trailing .get() if present
                        if (rawAlias.endsWith(".get")) rawAlias = rawAlias.substring(0, rawAlias.length() - 4);
                        String libKey = normalizeCatalogKey(rawAlias);
                        DependencyCoord dc = catalog.libraries.get(libKey);
                        if (dc != null) {
                            addCoord(cfg, dc.group, dc.artifact, dc.version, isBom, deps, boms, seenDeps, seenBoms);
                        }
                    }
                }
            }
        }
    }

    private static List<BuildConfigField> parseBuildConfigFields(
            String strippedGradle,
            String namespace,
            Map<String, String> vars,
            VersionCatalog catalog
    ) {
        Map<String, BuildConfigField> byName = new LinkedHashMap<>();
        // Only pull from defaultConfig so debug/release overrides don't duplicate
        List<String> blocks = extractBlocks(strippedGradle, "defaultConfig");
        if (blocks.isEmpty()) blocks = Collections.singletonList(strippedGradle);
        Pattern p = Pattern.compile(
                "\\bbuildConfigField\\s*\\(?\\s*[\"']([^\"']+)[\"']\\s*,\\s*[\"']([^\"']+)[\"']\\s*,\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|'((?:\\\\.|[^'\\\\])*)')\\s*\\)?"
        );
        for (String block : blocks) {
            Matcher m = p.matcher(block);
            while (m.find()) {
                String type = m.group(1).trim();
                String name = m.group(2).trim();
                String rawVal = (m.group(3) != null ? m.group(3) : m.group(4)).trim();
                if (!namespace.isEmpty()) {
                    rawVal = rawVal.replace("${android.namespace}", namespace)
                            .replace("$android.namespace", namespace)
                            .replace("${namespace}", namespace)
                            .replace("$namespace", namespace);
                }
                rawVal = interpolate(rawVal, vars, catalog);
                // Unescape \" -> " for Java literal emission
                rawVal = rawVal.replace("\\\"", "\"");
                if (!name.isEmpty()) {
                    byName.put(name, new BuildConfigField(type, name, rawVal));
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    private static List<String> parseKotlinOptIns(String strippedGradle) {
        Set<String> optIns = new LinkedHashSet<>();
        Matcher m1 = Pattern.compile("-X?opt-in=([a-zA-Z0-9_.]+)").matcher(strippedGradle);
        while (m1.find()) optIns.add(m1.group(1).trim());
        Matcher m2 = Pattern.compile("optIn\\s*\\.\\s*add\\s*\\(\\s*[\"']([a-zA-Z0-9_.]+)[\"']\\s*\\)").matcher(strippedGradle);
        while (m2.find()) optIns.add(m2.group(1).trim());
        return new ArrayList<>(optIns);
    }

    private static void addCoord(
            String cfg,
            String group,
            String artifact,
            String version,
            boolean isBom,
            List<DependencyCoord> deps,
            List<DependencyCoord> boms,
            Set<String> seenDeps,
            Set<String> seenBoms
    ) {
        if (group.isEmpty() || artifact.isEmpty()) return;
        if (group.contains("$") || artifact.contains("$")) return;
        if (isBom) {
            String key = group + ":" + artifact + ":" + version;
            if (seenBoms.add(key)) {
                boms.add(new DependencyCoord(cfg, group, artifact, version, true));
            }
        } else {
            String key = group + ":" + artifact;
            if (seenDeps.add(key)) {
                deps.add(new DependencyCoord(cfg, group, artifact, version, false));
            }
        }
    }

    private static void parseVersionCatalog(String tomlText, VersionCatalog catalog) {
        if (tomlText == null || tomlText.isEmpty()) return;
        String section = "";
        Map<String, String> rawLibLines = new LinkedHashMap<>();

        for (String rawLine : tomlText.replace("\r\n", "\n").split("\n")) {
            String line = stripTomlComment(rawLine).trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length() - 1).trim().toLowerCase(Locale.US);
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = normalizeCatalogKey(line.substring(0, eq).trim());
            String value = line.substring(eq + 1).trim();

            switch (section) {
                case "versions" -> catalog.versions.put(key, unquote(value));
                case "libraries" -> rawLibLines.put(key, value);
                case "bundles" -> {
                    List<String> items = new ArrayList<>();
                    Matcher m = Pattern.compile("[\"']([^\"']+)[\"']").matcher(value);
                    while (m.find()) {
                        items.add(normalizeCatalogKey(m.group(1)));
                    }
                    catalog.bundles.put(key, items);
                }
            }
        }

        // Resolve library entries after all [versions] are read
        for (Map.Entry<String, String> e : rawLibLines.entrySet()) {
            String key = e.getKey();
            String val = e.getValue();
            if (val.startsWith("\"") || val.startsWith("'")) {
                String coord = unquote(val);
                String[] parts = coord.split(":");
                if (parts.length >= 2) {
                    String ver = parts.length >= 3 ? parts[2] : "";
                    catalog.libraries.put(key, new DependencyCoord("implementation", parts[0], parts[1], ver, false));
                }
            } else if (val.startsWith("{")) {
                String module = matchGroup(val, "module\\s*=\\s*[\"']([^\"']+)[\"']");
                String group = "";
                String name = "";
                if (!module.isEmpty() && module.contains(":")) {
                    String[] mp = module.split(":");
                    group = mp[0].trim();
                    name = mp[1].trim();
                } else {
                    group = matchGroup(val, "group\\s*=\\s*[\"']([^\"']+)[\"']");
                    name = matchGroup(val, "name\\s*=\\s*[\"']([^\"']+)[\"']");
                }
                String versionRef = matchGroup(val, "version\\.ref\\s*=\\s*[\"']([^\"']+)[\"']");
                String version = "";
                if (!versionRef.isEmpty()) {
                    version = catalog.versions.getOrDefault(normalizeCatalogKey(versionRef), "");
                } else {
                    version = matchGroup(val, "(?<![a-zA-Z.])version\\s*=\\s*[\"']([^\"']+)[\"']");
                }
                if (!group.isEmpty() && !name.isEmpty()) {
                    catalog.libraries.put(key, new DependencyCoord("implementation", group, name, version, false));
                }
            }
        }
    }

    private static String normalizeCatalogKey(String raw) {
        return raw.trim().toLowerCase(Locale.US).replace('_', '.').replace('-', '.');
    }

    private static Map<String, File> parseIncludedModules(File rootDir, String settingsText) {
        Map<String, File> modules = new LinkedHashMap<>();
        if (settingsText == null || settingsText.isEmpty()) return modules;

        String stripped = stripComments(settingsText);
        // Match include(":app", ":lib") or include ':app', ':lib'
        Pattern incLine = Pattern.compile("(?m)^\\s*include\\s*(?:\\(([^)]+)\\)|(.+))$");
        Matcher m = incLine.matcher(stripped);
        Pattern qStr = Pattern.compile("[\"']([^\"']+)[\"']");
        while (m.find()) {
            String args = m.group(1) != null ? m.group(1) : m.group(2);
            Matcher qm = qStr.matcher(args);
            while (qm.find()) {
                String modPath = qm.group(1).trim();
                if (!modPath.startsWith(":")) modPath = ":" + modPath;
                String rel = modPath.substring(1).replace(':', '/');
                modules.put(modPath, new File(rootDir, rel));
            }
        }

        // Handle custom projectDir overrides: project(":foo").projectDir = file("bar/foo")
        Pattern pDir = Pattern.compile("project\\s*\\(\\s*[\"'](:?[^\"']+)[\"']\\s*\\)\\s*\\.projectDir\\s*=\\s*(?:new\\s+File|file)\\s*\\(\\s*(?:rootDir\\s*,\\s*)?[\"']([^\"']+)[\"']\\s*\\)");
        Matcher pm = pDir.matcher(stripped);
        while (pm.find()) {
            String modPath = pm.group(1).trim();
            if (!modPath.startsWith(":")) modPath = ":" + modPath;
            File customDir = new File(rootDir, pm.group(2).trim());
            modules.put(modPath, customDir);
        }

        return modules;
    }

    private static void discoverModulesFallback(File rootDir, Map<String, File> modules) {
        File appDir = new File(rootDir, "app");
        if (new File(appDir, "src/main").isDirectory()) {
            modules.put(":app", appDir);
        }
        if (new File(rootDir, "src/main").isDirectory()) {
            modules.put(":", rootDir);
        }
        File[] children = rootDir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (!c.isDirectory() || c.getName().startsWith(".") || c.getName().equals("app")
                        || c.getName().equals("gradle") || c.getName().equals("build")) {
                    continue;
                }
                if (new File(c, "src/main").isDirectory()
                        || new File(c, "build.gradle").isFile()
                        || new File(c, "build.gradle.kts").isFile()) {
                    modules.put(":" + c.getName(), c);
                }
            }
        }
    }

    private static void extractMavenRepositories(String gradleText, Set<String> out) {
        if (gradleText == null || gradleText.isEmpty()) return;
        String stripped = stripComments(gradleText);
        if (stripped.contains("jitpack.io")) {
            out.add("https://jitpack.io");
        }
        Matcher m = Pattern.compile("url\\s*(?:=|\\s)\\s*(?:uri\\s*\\(\\s*)?[\"'](https://[^\"'\\s)]+)[\"']").matcher(stripped);
        while (m.find()) {
            String url = m.group(1).trim();
            if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            out.add(url);
        }
    }

    private static void parseProperties(String text, Map<String, String> out) {
        if (text == null || text.isEmpty()) return;
        for (String line : text.replace("\r\n", "\n").split("\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) continue;
            int sep = t.indexOf('=');
            if (sep <= 0) sep = t.indexOf(':');
            if (sep > 0) {
                String k = t.substring(0, sep).trim();
                String v = t.substring(sep + 1).trim();
                out.put(k, v);
            }
        }
    }

    private static void extractVariables(String gradleText, Map<String, String> out) {
        if (gradleText == null || gradleText.isEmpty()) return;
        String stripped = stripComments(gradleText);

        // def foo = "bar" / val foo = "bar" / ext.foo = "bar"
        Pattern assign = Pattern.compile("(?m)^\\s*(?:def|val|var|ext\\.|final\\s+\\w+)\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*[\"']?([^\"'\\r\\n;]+)[\"']?");
        Matcher m = assign.matcher(stripped);
        while (m.find()) {
            String v = m.group(2).trim();
            if (!looksLikeExpression(v)) {
                out.put(m.group(1).trim(), v);
            }
        }

        // extra["foo"] = "bar"
        Pattern extraKts = Pattern.compile("extra\\s*\\[\\s*[\"']([^\"']+)[\"']\\s*]\\s*=\\s*[\"']?([^\"'\\r\\n;]+)[\"']?");
        Matcher em = extraKts.matcher(stripped);
        while (em.find()) {
            String v = em.group(2).trim();
            if (!looksLikeExpression(v)) {
                out.put(em.group(1).trim(), v);
            }
        }

        // Inside ext { key = "value" }
        for (String block : extractBlocks(stripped, "ext")) {
            Matcher bm = Pattern.compile("(?m)^\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*[=\\s]\\s*[\"']([^\"']+)[\"']").matcher(block);
            while (bm.find()) {
                out.put(bm.group(1).trim(), bm.group(2).trim());
            }
            Matcher nm = Pattern.compile("(?m)^\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*([0-9][0-9.]*)").matcher(block);
            while (nm.find()) {
                out.put(nm.group(1).trim(), nm.group(2).trim());
            }
        }
    }

    private static boolean looksLikeExpression(String v) {
        if (v == null || v.isEmpty()) return false;
        return v.contains("{") || v.contains("}") || v.contains("(") || v.contains(")")
                || v.contains("?:") || v.contains("?") || v.contains("==") || v.contains("!=")
                || v.contains("&&") || v.contains("||") || v.contains("+ ") || v.contains(" +")
                || v.contains(" if ") || v.contains(" else ");
    }

    private static String resolveJavaVersion(String strippedGradle, boolean defaultEleven) {
        Matcher m = Pattern.compile(
                "(?:sourceCompatibility|targetCompatibility|jvmTarget)\\s*(?:=|\\s)\\s*(?:JavaVersion\\.VERSION_|JvmTarget\\.JVM_|[\"'])?([0-9_]+)"
        ).matcher(strippedGradle);
        int maxMajor = 0;
        while (m.find()) {
            String raw = m.group(1).replace('_', '.');
            if (raw.startsWith("1.")) raw = raw.substring(2);
            try {
                int major = Integer.parseInt(raw.split("\\.")[0]);
                if (major > maxMajor) maxMajor = major;
            } catch (NumberFormatException ignored) {
            }
        }
        // Sketchware Pro BuildSettings supports up to JVM target 11
        if (maxMajor >= 11) return "11";
        if (maxMajor == 10) return "10";
        if (maxMajor == 9) return "1.9";
        if (maxMajor == 8) return defaultEleven ? "11" : "1.8";
        return defaultEleven ? "11" : "1.8";
    }

    private static String resolveField(String text, String field, Map<String, String> vars, VersionCatalog catalog) {
        // Direct quoted literal
        String val = matchGroup(text, "\\b" + field + "\\s*(?:=|\\s)\\s*[\"']([^\"']+)[\"']");
        if (!val.isEmpty()) {
            String resolved = interpolate(val, vars, catalog);
            return looksLikeExpression(resolved) ? "" : resolved;
        }
        // Catalog or variable reference: e.g. versionName = libs.versions.appVersion.get()
        String ref = matchGroup(text, "\\b" + field + "\\s*(?:=|\\s)\\s*([a-zA-Z0-9_.]+)");
        if (!ref.isEmpty()) {
            String resolved = resolveReference(ref, vars, catalog);
            return looksLikeExpression(resolved) ? "" : resolved;
        }
        return "";
    }

    private static String resolveSdkField(String text, String fieldRegex, Map<String, String> vars, VersionCatalog catalog) {
        String num = matchGroup(text, "\\b" + fieldRegex + "\\s*(?:=|\\s)\\s*(\\d+)");
        if (!num.isEmpty()) return num;

        String ref = matchGroup(text, "\\b" + fieldRegex + "\\s*(?:=|\\s)\\s*(?:rootProject\\.ext\\.)?([a-zA-Z0-9_.]+)");
        if (!ref.isEmpty()) {
            String resolved = resolveReference(ref, vars, catalog);
            String digits = matchGroup(resolved, "(\\d+)");
            if (!digits.isEmpty()) return digits;
        }
        return "";
    }

    private static String resolveReference(String ref, Map<String, String> vars, VersionCatalog catalog) {
        String clean = ref.trim();
        if (clean.endsWith(".get()")) clean = clean.substring(0, clean.length() - 6);
        if (clean.endsWith(".toInt()")) clean = clean.substring(0, clean.length() - 8);
        if (clean.endsWith(".get")) clean = clean.substring(0, clean.length() - 4);
        if (clean.startsWith("rootProject.ext.")) clean = clean.substring("rootProject.ext.".length());
        if (clean.startsWith("rootProject.extra.")) clean = clean.substring("rootProject.extra.".length());
        if (clean.startsWith("project.ext.")) clean = clean.substring("project.ext.".length());
        if (clean.startsWith("libs.versions.")) {
            String key = normalizeCatalogKey(clean.substring("libs.versions.".length()));
            return catalog.versions.getOrDefault(key, "");
        }
        return vars.getOrDefault(clean, "");
    }

    private static String interpolate(String raw, Map<String, String> vars, VersionCatalog catalog) {
        if (raw == null || !raw.contains("$")) return raw != null ? raw : "";
        String result = raw;
        // ${var}
        Matcher m1 = Pattern.compile("\\$\\{([^}]+)}").matcher(result);
        StringBuffer sb1 = new StringBuffer();
        while (m1.find()) {
            String expr = m1.group(1).trim();
            String rep = resolveReference(expr, vars, catalog);
            m1.appendReplacement(sb1, Matcher.quoteReplacement(rep.isEmpty() ? m1.group(0) : rep));
        }
        m1.appendTail(sb1);
        result = sb1.toString();

        // $var
        Matcher m2 = Pattern.compile("\\$([a-zA-Z_][a-zA-Z0-9_]*)").matcher(result);
        StringBuffer sb2 = new StringBuffer();
        while (m2.find()) {
            String expr = m2.group(1).trim();
            String rep = resolveReference(expr, vars, catalog);
            m2.appendReplacement(sb2, Matcher.quoteReplacement(rep.isEmpty() ? m2.group(0) : rep));
        }
        m2.appendTail(sb2);
        return sb2.toString();
    }

    private static List<String> extractBlockNames(String text, String blockKeyword) {
        Set<String> names = new LinkedHashSet<>();
        for (String block : extractBlocks(text, blockKeyword)) {
            Matcher m = Pattern.compile("(?m)^\\s*(?:create\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)|getByName\\s*\\(\\s*[\"']([^\"']+)[\"']\\s*\\)|([a-zA-Z_][a-zA-Z0-9_]*))\\s*\\{").matcher(block);
            while (m.find()) {
                String n = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
                if (n != null && !n.isEmpty() && !n.equals("all")) {
                    names.add(n);
                }
            }
        }
        return new ArrayList<>(names);
    }

    static List<String> extractBlocks(String text, String keyword) {
        List<String> blocks = new ArrayList<>();
        if (text == null || text.isEmpty()) return blocks;
        Pattern p = Pattern.compile("\\b" + Pattern.quote(keyword) + "\\s*\\{");
        Matcher m = p.matcher(text);
        while (m.find()) {
            int openBrace = m.end() - 1;
            int depth = 0;
            boolean inStr = false;
            char strQuote = 0;
            for (int i = openBrace; i < text.length(); i++) {
                char c = text.charAt(i);
                if (inStr) {
                    if (c == '\\' && i + 1 < text.length()) {
                        i++;
                    } else if (c == strQuote) {
                        inStr = false;
                    }
                    continue;
                }
                if (c == '"' || c == '\'') {
                    inStr = true;
                    strQuote = c;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        blocks.add(text.substring(openBrace + 1, i));
                        break;
                    }
                }
            }
        }
        return blocks;
    }

    private static void collectLocalLibFiles(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                collectLocalLibFiles(f, out);
            } else {
                String lower = f.getName().toLowerCase(Locale.US);
                if (lower.endsWith(".jar") || lower.endsWith(".aar")) {
                    out.add(f);
                }
            }
        }
    }

    private static boolean hasExtension(File dir, String ext) {
        if (!dir.isDirectory()) return false;
        File[] list = dir.listFiles();
        if (list == null) return false;
        for (File f : list) {
            if (f.isDirectory() && hasExtension(f, ext)) return true;
            if (f.getName().toLowerCase(Locale.US).endsWith(ext)) return true;
        }
        return false;
    }

    private static String readGradleFile(File dir) {
        File groovy = new File(dir, "build.gradle");
        if (groovy.isFile()) return readText(groovy);
        File kts = new File(dir, "build.gradle.kts");
        if (kts.isFile()) return readText(kts);
        return "";
    }

    private static String readSettingsFile(File dir) {
        File groovy = new File(dir, "settings.gradle");
        if (groovy.isFile()) return readText(groovy);
        File kts = new File(dir, "settings.gradle.kts");
        if (kts.isFile()) return readText(kts);
        return "";
    }

    private static String stripComments(String src) {
        if (src == null || src.isEmpty()) return "";
        StringBuilder out = new StringBuilder(src.length());
        boolean inLine = false;
        boolean inBlock = false;
        boolean inStr = false;
        char quote = 0;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            char next = (i + 1 < src.length()) ? src.charAt(i + 1) : 0;
            if (inLine) {
                if (c == '\n') {
                    inLine = false;
                    out.append(c);
                }
                continue;
            }
            if (inBlock) {
                if (c == '*' && next == '/') {
                    inBlock = false;
                    i++;
                }
                continue;
            }
            if (inStr) {
                out.append(c);
                if (c == '\\' && i + 1 < src.length()) {
                    out.append(next);
                    i++;
                } else if (c == quote) {
                    inStr = false;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLine = true;
                i++;
            } else if (c == '/' && next == '*') {
                inBlock = true;
                i++;
            } else {
                if (c == '"' || c == '\'') {
                    inStr = true;
                    quote = c;
                }
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String stripTomlComment(String line) {
        boolean inStr = false;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inStr) {
                if (c == '\\' && i + 1 < line.length()) i++;
                else if (c == quote) inStr = false;
            } else {
                if (c == '"' || c == '\'') {
                    inStr = true;
                    quote = c;
                } else if (c == '#') {
                    return line.substring(0, i);
                }
            }
        }
        return line;
    }

    private static String unquote(String s) {
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static String matchGroup(String text, String pattern) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = Pattern.compile(pattern).matcher(text);
        return m.find() && m.groupCount() >= 1 ? m.group(1).trim() : "";
    }

    private static String readText(File file) {
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 4 * 1024 * 1024)];
            int read = 0;
            int n;
            while (read < buf.length && (n = fis.read(buf, read, buf.length - read)) > 0) {
                read += n;
            }
            return new String(buf, 0, read, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
