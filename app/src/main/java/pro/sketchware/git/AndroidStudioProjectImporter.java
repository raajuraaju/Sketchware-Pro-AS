package pro.sketchware.git;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.gson.Gson;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import mod.hey.studios.build.BuildSettings;
import mod.hey.studios.compiler.kotlin.ComposeDependencyManager;
import mod.hey.studios.project.ProjectSettings;
import mod.hey.studios.project.backup.BackupFactory;
import mod.hilal.saif.android_manifest.AndroidManifestInjector;
import pro.sketchware.utility.FileUtil;
import pro.sketchware.utility.SketchwareUtil;

/**
 * Android Studio–style project importer and Git cloner for Sketchware Pro.
 * <p>
 * Supports:
 * <ul>
 *     <li>Real JGit {@code git clone} with history/branches/pull/diff (with GitHub ZIP fallback)</li>
 *     <li>Full Gradle static parsing ({@code build.gradle(.kts)}, {@code libs.versions.toml},
 *         {@code gradle.properties}, {@code ext}/{@code val}, {@code platform(...)} BOMs)</li>
 *     <li>Multi-module discovery &amp; recursive {@code project(":lib")} merging + flavor/buildType choice</li>
 *     <li>{@code libs/*.jar/*.aar} (D8 dexed &amp; registered) and {@code jniLibs/*.so} copy</li>
 *     <li>Automatic Maven dependency download via {@code DependencyResolver} + custom repos</li>
 *     <li>Optional best-effort XML layout &amp; Java-to-Blocks visual conversion</li>
 * </ul>
 */
public final class AndroidStudioProjectImporter {

    public interface ImportCallback {
        void onImportSuccess(String scId, String projectName);
        void onImportError(String errorMessage);
    }

    public static final class ImportOptions {
        public boolean useJGitClone = true;
        public boolean resolveGradleDeps = true;
        public boolean copyLocalLibsAndJni = true;
        public boolean convertVisualBlocks = false;
    }

    private static final class Result {
        final String scId;
        final String projectName;
        final String summary;

        Result(String scId, String projectName, String summary) {
            this.scId = scId;
            this.projectName = projectName;
            this.summary = summary;
        }
    }

    private AndroidStudioProjectImporter() {
    }

    public static void showGitCloneDialog(Activity activity, ImportCallback callback) {
        if (activity == null || activity.isFinishing()) return;

        int pad = dp(activity, 18);
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, dp(activity, 8), pad, 0);

        TextView hint = new TextView(activity);
        hint.setText("Enter a Git repository URL (GitHub, GitLab, etc.) or owner/repo");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hint.setPadding(0, 0, 0, dp(activity, 8));
        layout.addView(hint);

        EditText etUrl = new EditText(activity);
        etUrl.setHint("https://github.com/owner/repo.git");
        etUrl.setSingleLine(true);
        layout.addView(etUrl);

        EditText etBranch = new EditText(activity);
        etBranch.setHint("Branch (optional, auto-detects default)");
        etBranch.setSingleLine(true);
        layout.addView(etBranch);

        EditText etToken = new EditText(activity);
        etToken.setHint("Git Token (optional, for private repos)");
        etToken.setSingleLine(true);
        etToken.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        String savedToken = activity.getSharedPreferences("sw_github_sync", Context.MODE_PRIVATE)
                .getString("pat", "");
        if (!savedToken.isEmpty()) etToken.setText(savedToken);
        layout.addView(etToken);

        CheckBox cbGit = new CheckBox(activity);
        cbGit.setText("Use real Git clone (history, pull, diff, push)");
        cbGit.setChecked(true);
        layout.addView(cbGit);

        CheckBox cbDeps = new CheckBox(activity);
        cbDeps.setText("Resolve Gradle dependencies (Maven / BOM / TOML)");
        cbDeps.setChecked(true);
        layout.addView(cbDeps);

        CheckBox cbLibs = new CheckBox(activity);
        cbLibs.setText("Copy libs/*.jar/*.aar & jniLibs/*.so");
        cbLibs.setChecked(true);
        layout.addView(cbLibs);

        CheckBox cbVisual = new CheckBox(activity);
        cbVisual.setText("Convert XML layouts & Java to visual blocks");
        cbVisual.setChecked(false);
        layout.addView(cbVisual);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(layout);

        new MaterialAlertDialogBuilder(activity)
                .setTitle("Clone Repository (Android Studio Mode)")
                .setView(scroll)
                .setPositiveButton("Clone & Import", (d, w) -> {
                    String rawUrl = etUrl.getText().toString().trim();
                    String branch = etBranch.getText().toString().trim();
                    String token = etToken.getText().toString().trim();
                    if (rawUrl.isEmpty()) {
                        SketchwareUtil.toastError("Enter a repository URL");
                        return;
                    }
                    if (!token.isEmpty()) {
                        activity.getSharedPreferences("sw_github_sync", Context.MODE_PRIVATE)
                                .edit().putString("pat", token).apply();
                    }
                    ImportOptions opts = new ImportOptions();
                    opts.useJGitClone = cbGit.isChecked();
                    opts.resolveGradleDeps = cbDeps.isChecked();
                    opts.copyLocalLibsAndJni = cbLibs.isChecked();
                    opts.convertVisualBlocks = cbVisual.isChecked();
                    cloneFromGitHub(activity, rawUrl, branch, token, opts, callback);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    public static void cloneFromGitHub(
            Activity activity,
            String repoUrlOrSlug,
            String branch,
            String token,
            ImportCallback callback
    ) {
        cloneFromGitHub(activity, repoUrlOrSlug, branch, token, new ImportOptions(), callback);
    }

    public static void cloneFromGitHub(
            Activity activity,
            String repoUrlOrSlug,
            String branch,
            String token,
            ImportOptions options,
            ImportCallback callback
    ) {
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        AlertDialog progressDlg = new MaterialAlertDialogBuilder(activity)
                .setTitle("Cloning Repository")
                .setMessage("Starting...")
                .setNegativeButton("Skip Remaining Deps", (d, w) -> {
                    cancelFlag.set(true);
                    SketchwareUtil.toast("Will skip remaining dependencies after current step...");
                })
                .setCancelable(false)
                .show();
        Handler main = new Handler(Looper.getMainLooper());

        new Thread(() -> {
            File staging = new File(activity.getCacheDir(), "as_clone_" + System.currentTimeMillis());
            File tempZip = null;
            boolean usedRealGit = false;
            String gitFallbackReason = null;

            try {
                // 1. Try real JGit clone first if enabled
                if (options.useJGitClone) {
                    try {
                        updateMsg(main, activity, progressDlg, "Cloning with JGit (preserving history)...");
                        JGitManager.cloneRepository(repoUrlOrSlug, branch, token, staging,
                                msg -> updateMsg(main, activity, progressDlg, msg));
                        usedRealGit = new File(staging, ".git").isDirectory();
                    } catch (Exception gitErr) {
                        gitFallbackReason = gitErr.getMessage();
                        FileUtil.deleteFile(staging.getAbsolutePath());
                        updateMsg(main, activity, progressDlg, "JGit failed, falling back to GitHub ZIP...");
                    }
                }

                // 2. Fallback to GitHub ZIP archive if JGit disabled or failed
                if (!usedRealGit) {
                    String slug = parseGitHubSlug(repoUrlOrSlug);
                    if (slug == null) {
                        throw new IllegalArgumentException(gitFallbackReason != null
                                ? "Clone failed: " + gitFallbackReason
                                : "Invalid GitHub URL or owner/repo: " + repoUrlOrSlug);
                    }
                    tempZip = downloadGitHubZip(activity, slug, branch, token);
                    staging.mkdirs();
                    unzipSafe(tempZip, staging);
                }

                String repoName = inferRepoName(repoUrlOrSlug);
                Result res = importDirectoryInternal(
                        activity,
                        staging,
                        repoName,
                        usedRealGit,
                        gitFallbackReason,
                        options,
                        cancelFlag,
                        msg -> updateMsg(main, activity, progressDlg, msg)
                );

                main.post(() -> {
                    if (!activity.isFinishing() && progressDlg.isShowing()) progressDlg.dismiss();
                    if (callback != null) callback.onImportSuccess(res.scId, res.projectName);
                    showSummaryDialog(activity, "Import Complete: " + res.projectName, res.summary);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (!activity.isFinishing() && progressDlg.isShowing()) progressDlg.dismiss();
                    if (callback != null) callback.onImportError(e.getMessage());
                });
            } finally {
                if (tempZip != null && tempZip.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tempZip.delete();
                }
                if (staging.exists()) {
                    FileUtil.deleteFile(staging.getAbsolutePath());
                }
            }
        }).start();
    }

    public static void importZipWithDialog(Activity activity, File zipFile, ImportCallback callback) {
        if (activity == null || zipFile == null || !zipFile.exists()) return;

        int pad = dp(activity, 18);
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, dp(activity, 8), pad, 0);

        CheckBox cbDeps = new CheckBox(activity);
        cbDeps.setText("Resolve Gradle dependencies (Maven / BOM / TOML)");
        cbDeps.setChecked(true);
        layout.addView(cbDeps);

        CheckBox cbLibs = new CheckBox(activity);
        cbLibs.setText("Copy libs/*.jar/*.aar & jniLibs/*.so");
        cbLibs.setChecked(true);
        layout.addView(cbLibs);

        CheckBox cbVisual = new CheckBox(activity);
        cbVisual.setText("Convert XML layouts & Java to visual blocks");
        cbVisual.setChecked(false);
        layout.addView(cbVisual);

        new MaterialAlertDialogBuilder(activity)
                .setTitle("Import Android Studio ZIP")
                .setView(layout)
                .setPositiveButton("Import", (d, w) -> {
                    ImportOptions opts = new ImportOptions();
                    opts.useJGitClone = false;
                    opts.resolveGradleDeps = cbDeps.isChecked();
                    opts.copyLocalLibsAndJni = cbLibs.isChecked();
                    opts.convertVisualBlocks = cbVisual.isChecked();
                    runZipImport(activity, zipFile, opts, callback);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void runZipImport(Activity activity, File zipFile, ImportOptions opts, ImportCallback callback) {
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        AlertDialog progressDlg = new MaterialAlertDialogBuilder(activity)
                .setTitle("Importing Android Studio Project")
                .setMessage("Extracting archive...")
                .setNegativeButton("Skip Remaining Deps", (d, w) -> {
                    cancelFlag.set(true);
                    SketchwareUtil.toast("Will skip remaining dependencies after current step...");
                })
                .setCancelable(false)
                .show();
        Handler main = new Handler(Looper.getMainLooper());

        new Thread(() -> {
            File staging = new File(activity.getCacheDir(), "as_import_" + System.currentTimeMillis());
            try {
                staging.mkdirs();
                unzipSafe(zipFile, staging);
                String fallbackName = FileUtil.getFileNameNoExtension(zipFile.getName());
                Result res = importDirectoryInternal(
                        activity,
                        staging,
                        fallbackName,
                        false,
                        null,
                        opts,
                        cancelFlag,
                        msg -> updateMsg(main, activity, progressDlg, msg)
                );
                main.post(() -> {
                    if (!activity.isFinishing() && progressDlg.isShowing()) progressDlg.dismiss();
                    if (callback != null) callback.onImportSuccess(res.scId, res.projectName);
                    showSummaryDialog(activity, "Import Complete: " + res.projectName, res.summary);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (!activity.isFinishing() && progressDlg.isShowing()) progressDlg.dismiss();
                    if (callback != null) callback.onImportError(e.getMessage());
                });
            } finally {
                if (staging.exists()) {
                    FileUtil.deleteFile(staging.getAbsolutePath());
                }
            }
        }).start();
    }

    private static Result importDirectoryInternal(
            Activity activity,
            File extractedRoot,
            String fallbackName,
            boolean usedRealGit,
            String gitFallbackReason,
            ImportOptions options,
            AtomicBoolean cancelFlag,
            LocalLibsImporter.ProgressListener progress
    ) throws Exception {
        progress.onProgress("Analyzing Gradle project structure...");
        GradleProjectParser.ParsedProject parsed = GradleProjectParser.parse(extractedRoot);

        if (parsed.modules.isEmpty()) {
            throw new IllegalStateException("No Android module (src/main/) found in repository.");
        }

        // 1. Pick app module (prompt user if multiple exist)
        GradleProjectParser.ModuleInfo appModule;
        List<GradleProjectParser.ModuleInfo> candidates = parsed.appModules.isEmpty()
                ? new ArrayList<>(parsed.modules.values())
                : parsed.appModules;
        if (candidates.size() == 1) {
            appModule = candidates.get(0);
        } else {
            String[] labels = new String[candidates.size()];
            for (int i = 0; i < candidates.size(); i++) labels[i] = candidates.get(i).displayName();
            int chosen = promptChoiceBlocking(activity, "Select App Module", labels);
            appModule = candidates.get(Math.max(0, Math.min(chosen, candidates.size() - 1)));
        }

        // 2. Pick product flavor / build type if declared
        String selectedFlavor = "";
        if (!appModule.productFlavors.isEmpty()) {
            String[] flavors = appModule.productFlavors.toArray(new String[0]);
            int chosen = promptChoiceBlocking(activity, "Select Product Flavor", flavors);
            selectedFlavor = flavors[Math.max(0, Math.min(chosen, flavors.length - 1))];
        }
        String selectedBuildType = "debug";
        if (!appModule.buildTypes.isEmpty()) {
            List<String> btList = new ArrayList<>(appModule.buildTypes);
            if (!btList.contains("debug")) btList.add(0, "debug");
            String[] types = btList.toArray(new String[0]);
            int chosen = promptChoiceBlocking(activity, "Select Build Type", types);
            selectedBuildType = types[Math.max(0, Math.min(chosen, types.length - 1))];
        }

        // 3. Collect module closure (all referenced local :lib modules + selected app module)
        List<GradleProjectParser.ModuleInfo> closure = parsed.collectModuleClosure(appModule);

        // 4. Determine app metadata from parsed Gradle + AndroidManifest.xml
        String manifestText = "";
        if (appModule.srcMain != null) {
            File mf = new File(appModule.srcMain, "AndroidManifest.xml");
            if (mf.isFile()) manifestText = FileUtil.readFile(mf.getAbsolutePath());
        }

        String pkg = !appModule.applicationId.isEmpty() ? appModule.applicationId : appModule.namespace;
        if (pkg.isEmpty()) pkg = "com.imported." + sanitizePkgPart(fallbackName);

        String appName = extractRegex(manifestText, "android:label\\s*=\\s*[\"']([^\"'@]+)[\"']");
        if (appName.isEmpty() && appModule.srcMain != null) {
            File stringsXml = new File(appModule.srcMain, "res/values/strings.xml");
            if (stringsXml.isFile()) {
                appName = extractRegex(FileUtil.readFile(stringsXml.getAbsolutePath()),
                        "<string[^>]*name=[\"']app_name[\"'][^>]*>([^<]+)</string>");
            }
        }
        if (appName.isEmpty()) appName = fallbackName.replaceAll("[-_]+", " ").trim();
        if (appName.isEmpty()) appName = "Imported App";

        String minSdk = !appModule.minSdk.isEmpty() ? appModule.minSdk : "24";
        String targetSdk = !appModule.targetSdk.isEmpty() ? appModule.targetSdk : "34";
        String verCode = !appModule.versionCode.isEmpty() ? appModule.versionCode : "1";
        String verName = !appModule.versionName.isEmpty() ? appModule.versionName : "1.0";
        int minSdkInt;
        try {
            minSdkInt = Integer.parseInt(minSdk);
        } catch (NumberFormatException e) {
            minSdkInt = 24;
        }

        // 5. Allocate Sketchware project directories
        String scId = BackupFactory.getNewScId();
        File baseExt = Environment.getExternalStorageDirectory();
        File myscDir = new File(baseExt, ".sketchware/mysc/list/" + scId);
        File dataDir = new File(baseExt, ".sketchware/data/" + scId);
        File filesDir = new File(dataDir, "files");
        File javaDestRoot = new File(filesDir, "java");
        File resDestRoot = new File(filesDir, "resource");
        File assetsDestRoot = new File(filesDir, "assets");
        myscDir.mkdirs();
        javaDestRoot.mkdirs();
        resDestRoot.mkdirs();
        assetsDestRoot.mkdirs();

        HashMap<String, Object> projMeta = new HashMap<>();
        projMeta.put("sc_id", scId);
        projMeta.put("my_app_name", appName);
        projMeta.put("my_ws_name", appName);
        projMeta.put("my_sc_pkg_name", pkg);
        projMeta.put("sc_ver_code", verCode);
        projMeta.put("sc_ver_name", verName);
        projMeta.put("sketchware_ver", "1");
        projMeta.put("color_primary", "#FF3F51B5");
        projMeta.put("color_primary_dark", "#FF303F9F");
        projMeta.put("color_accent", "#FFFF4081");
        projMeta.put("color_control_highlight", "#20000000");
        projMeta.put("color_control_normal", "#FF57708A");
        projMeta.put("my_sc_reg_dt", String.valueOf(System.currentTimeMillis()));
        projMeta.put("custom_icon", false);
        writeEncrypted(new File(myscDir, "project"), new Gson().toJson(projMeta));

        // 6. Merge java/kotlin/res/assets/jniLibs across all modules & selected source sets
        boolean hasKotlin = false;
        boolean hasCompose = false;
        int sourceFilesCopied = 0;
        int resFilesCopied = 0;
        int assetFilesCopied = 0;
        List<File> allLocalLibs = new ArrayList<>();
        List<File> allJniDirs = new ArrayList<>();

        for (GradleProjectParser.ModuleInfo mod : closure) {
            progress.onProgress("Copying module " + mod.path + "...");
            hasKotlin |= mod.usesKotlin;
            hasCompose |= mod.usesCompose;
            allLocalLibs.addAll(mod.localLibFiles);

            String modFlavor = (mod == appModule) ? selectedFlavor : "";
            String modBt = (mod == appModule) ? selectedBuildType : "";
            List<File> sourceSets = GradleProjectParser.collectSourceSets(mod, modFlavor, modBt);
            for (File ss : sourceSets) {
                for (String srcDirName : new String[]{"java", "kotlin"}) {
                    File srcDir = new File(ss, srcDirName);
                    if (srcDir.isDirectory()) {
                        SourceStats st = copySources(srcDir, javaDestRoot);
                        hasKotlin |= st.hasKt;
                        hasCompose |= st.hasCompose;
                        sourceFilesCopied += st.count;
                    }
                }
                File resDir = new File(ss, "res");
                if (resDir.isDirectory()) {
                    resFilesCopied += copyDirCounting(resDir, resDestRoot);
                }
                File assetsDir = new File(ss, "assets");
                if (assetsDir.isDirectory()) {
                    assetFilesCopied += copyDirCounting(assetsDir, assetsDestRoot);
                }
                File jniDir = new File(ss, "jniLibs");
                if (jniDir.isDirectory()) {
                    allJniDirs.add(jniDir);
                }
            }
            allJniDirs.addAll(mod.jniLibDirs);
        }

        // 7. Save custom AndroidManifest.xml via AndroidManifestInjector (Injection/androidmanifest/custom_AndroidManifest.xml)
        boolean manifestSaved = false;
        if (!manifestText.isEmpty()) {
            if (!manifestText.contains("package=\"") && !pkg.isEmpty()) {
                manifestText = manifestText.replaceFirst("<manifest", "<manifest package=\"" + pkg + "\"");
            }
            AndroidManifestInjector.setCustomAndroidManifest(scId, manifestText, null);
            manifestSaved = true;
        }

        // 8. Initialize minimal empty Sketchware data files & AppCompat library
        FileUtil.writeFile(new File(dataDir, "file").getAbsolutePath(), "");
        FileUtil.writeFile(new File(dataDir, "logic").getAbsolutePath(), "");
        FileUtil.writeFile(new File(dataDir, "view").getAbsolutePath(), "");
        FileUtil.writeFile(new File(dataDir, "resource").getAbsolutePath(), "");
        FileUtil.writeFile(new File(dataDir, "library").getAbsolutePath(), "{\"compat\":{\"useYn\":\"Y\",\"data\":\"\"}}");

        // 9. Configure ProjectSettings & BuildSettings (JVM target + Kotlin opt-ins!)
        String targetJavaVer = (appModule.javaVersion != null && !appModule.javaVersion.isEmpty())
                ? appModule.javaVersion
                : ((hasKotlin || hasCompose) ? BuildSettings.SETTING_JAVA_VERSION_11 : BuildSettings.SETTING_JAVA_VERSION_1_8);
        if ((hasKotlin || hasCompose) && BuildSettings.SETTING_JAVA_VERSION_1_8.equals(targetJavaVer)) {
            targetJavaVer = BuildSettings.SETTING_JAVA_VERSION_11;
        }

        // Collect all Kotlin opt-ins across included modules
        List<String> allOptIns = new ArrayList<>();
        for (GradleProjectParser.ModuleInfo mod : closure) {
            for (String opt : mod.kotlinOptIns) {
                if (!allOptIns.contains(opt)) allOptIns.add(opt);
            }
        }

        ProjectSettings ps = new ProjectSettings(scId);
        ps.setValue(ProjectSettings.SETTING_MINIMUM_SDK_VERSION, minSdk);
        ps.setValue(ProjectSettings.SETTING_TARGET_SDK_VERSION, targetSdk);
        ps.setValue(ProjectSettings.SETTING_ENABLE_COMPOSE, hasCompose ? "true" : "false");
        if (!allOptIns.isEmpty()) {
            ps.setValue("kotlin_opt_ins", String.join(",", allOptIns));
        }

        BuildSettings bs = new BuildSettings(scId);
        bs.setValue(BuildSettings.SETTING_JAVA_VERSION, targetJavaVer);

        // 9b. Generate BuildConfig.java if project enables buildConfig / declares buildConfigField
        boolean buildConfigGenerated = false;
        if (appModule.hasBuildConfig || !appModule.buildConfigFields.isEmpty()) {
            buildConfigGenerated = generateBuildConfig(
                    javaDestRoot,
                    !appModule.namespace.isEmpty() ? appModule.namespace : pkg,
                    pkg,
                    selectedBuildType,
                    verCode,
                    verName,
                    appModule.buildConfigFields
            );
        }

        // 10. Compose setup: use bundled offline compose.zip ONLY if project doesn't declare a newer Compose BOM
        boolean newerComposeBom = hasCompose && LocalLibsImporter.hasNewerComposeBom(closure);
        boolean composePackReady = false;
        String composePackMsg = "";
        if (hasCompose && !newerComposeBom) {
            progress.onProgress("Setting up Jetpack Compose pack (Material3 + compiler plugin)...");
            CountDownLatch composeLatch = new CountDownLatch(1);
            boolean[] okHolder = new boolean[]{false};
            String[] msgHolder = new String[]{""};
            ComposeDependencyManager.setupComposeForProject(activity, scId, new ComposeDependencyManager.ProgressCallback() {
                @Override
                public void onStatus(String message) {
                    progress.onProgress(message);
                }

                @Override
                public void onComplete(boolean success, String summary) {
                    okHolder[0] = success;
                    msgHolder[0] = summary != null ? summary : "";
                    composeLatch.countDown();
                }
            });
            try {
                composeLatch.await();
            } catch (InterruptedException ignored) {
            }
            composePackReady = okHolder[0];
            composePackMsg = msgHolder[0];
        } else if (newerComposeBom) {
            composePackMsg = "Using newer Maven Compose BOM (skipped older bundled 1.7.6 pack)";
        }

        // 11. Copy jniLibs + local libs/*.jar/*.aar + resolve Gradle Maven dependencies
        LocalLibsImporter.ImportReport libReport = new LocalLibsImporter.ImportReport();
        if (options.copyLocalLibsAndJni) {
            progress.onProgress("Copying native libs (jniLibs)...");
            libReport.jniFilesCopied = LocalLibsImporter.copyJniLibs(allJniDirs, scId);
            LocalLibsImporter.importLocalLibFiles(allLocalLibs, scId, minSdkInt, libReport, progress);
        }
        if (options.resolveGradleDeps) {
            LocalLibsImporter.resolveGradleDependencies(
                    parsed, closure, scId, minSdkInt, composePackReady, cancelFlag, libReport, progress
            );
        }

        // 12. Optional best-effort visual layout + Java-to-Blocks conversion
        VisualProjectConverter.ConversionReport convReport = null;
        if (options.convertVisualBlocks) {
            progress.onProgress("Converting layouts & Java to visual blocks...");
            convReport = VisualProjectConverter.convert(activity, scId, resDestRoot, javaDestRoot);
        }

        // 13. Attach real .git repository to project if JGit clone succeeded
        boolean gitAttached = false;
        if (usedRealGit) {
            progress.onProgress("Attaching Git repository history...");
            String relMod = computeRelativePath(extractedRoot, appModule.dir);
            gitAttached = JGitManager.attachRepoToProject(extractedRoot, scId);
            if (gitAttached) {
                JGitManager.saveModuleRelativePath(activity, scId, relMod);
            }
        }

        // 14. Build clear summary report
        String compileSdkLabel = !appModule.compileSdk.isEmpty() ? appModule.compileSdk : targetSdk;
        StringBuilder sb = new StringBuilder();
        sb.append("App: ").append(appName).append("\n");
        sb.append("Package: ").append(pkg).append("\n");
        sb.append("SDK: minSdk ").append(minSdk).append(" / targetSdk ").append(targetSdk)
                .append(" / compileSdk ").append(compileSdkLabel).append("\n");
        sb.append("JVM target: ").append(targetJavaVer).append("\n");
        sb.append("Version: ").append(verName).append(" (").append(verCode).append(")\n");
        sb.append("Module: ").append(appModule.path);
        if (!selectedFlavor.isEmpty()) sb.append("  Flavor: ").append(selectedFlavor);
        sb.append("  BuildType: ").append(selectedBuildType).append("\n");
        sb.append("Modules merged: ").append(closure.size()).append("\n");
        sb.append("Custom manifest saved: ").append(manifestSaved ? "Yes" : "No").append("\n");
        sb.append("BuildConfig.java generated: ").append(buildConfigGenerated ? "Yes" : "No").append("\n");
        sb.append("Kotlin detected: ").append(hasKotlin ? "Yes (auto-enabled by compiler)" : "No").append("\n");
        sb.append("Compose detected: ").append(hasCompose ? "Yes" : "No");
        if (hasCompose && !composePackMsg.isEmpty()) {
            sb.append(" (").append(composePackMsg).append(")");
        }
        sb.append("\n");
        sb.append("Git history: ").append(gitAttached ? "Yes (JGit — pull/diff/log/push ready)"
                : (gitFallbackReason != null ? "No (ZIP fallback: " + gitFallbackReason + ")" : "No (ZIP import)")).append("\n\n");

        sb.append("Files imported:\n");
        sb.append("  • Java/Kotlin: ").append(sourceFilesCopied).append("\n");
        sb.append("  • Resources: ").append(resFilesCopied).append("\n");
        sb.append("  • Assets: ").append(assetFilesCopied).append("\n");
        sb.append("  • Native libs (.so): ").append(libReport.jniFilesCopied).append("\n");
        sb.append("  • Local JAR/AAR: ").append(libReport.localJarsAarsImported).append("\n\n");

        sb.append("Dependencies:\n");
        sb.append("  • Version catalog entries: ").append(parsed.catalog.libraries.size()).append("\n");
        sb.append("  • Custom Maven repos added: ").append(libReport.mavenReposAdded).append("\n");
        sb.append("  • BOMs resolved: ").append(libReport.bomsResolved).append("\n");
        sb.append("  • Maven deps resolved: ").append(libReport.mavenDepsResolved).append("\n");
        sb.append("  • Compose deps covered offline: ").append(libReport.composeSkippedOffline).append("\n");
        sb.append("  • Built-in duplicates skipped: ").append(libReport.skippedBuiltIns).append("\n");
        sb.append("  • Older duplicate versions pruned: ").append(libReport.duplicatesRemoved).append("\n");
        if (libReport.cancelledEarly) {
            sb.append("  • Note: Remaining dependencies were skipped by user.\n");
        }
        if (!libReport.failedItems.isEmpty()) {
            sb.append("  • Unresolved/warnings (").append(libReport.failedItems.size()).append("):\n");
            int lim = Math.min(10, libReport.failedItems.size());
            for (int i = 0; i < lim; i++) {
                sb.append("      - ").append(libReport.failedItems.get(i)).append("\n");
            }
            if (libReport.failedItems.size() > lim) {
                sb.append("      ... and ").append(libReport.failedItems.size() - lim).append(" more\n");
            }
        }

        int maxSdkInt = 34;
        try {
            maxSdkInt = Integer.parseInt(compileSdkLabel);
        } catch (NumberFormatException ignored) {
        }
        if (maxSdkInt >= 35) {
            sb.append("\nTip: This project compiles against API ").append(maxSdkInt)
                    .append(". If compilation reports missing newer Android SDK symbols, set an API ")
                    .append(maxSdkInt).append(" android.jar in Build Settings → Custom android.jar.\n");
        }

        if (convReport != null) {
            sb.append("\nVisual Conversion (best-effort):\n");
            sb.append("  • Layouts converted: ").append(convReport.layoutsConverted)
                    .append(" (").append(convReport.viewBeansCreated).append(" views)\n");
            sb.append("  • Activities converted: ").append(convReport.activitiesConverted)
                    .append(" (").append(convReport.blocksCreated).append(" blocks, ")
                    .append(convReport.moreBlocksCreated).append(" MoreBlocks)\n");
            if (!convReport.skipped.isEmpty()) {
                sb.append("  • Skipped (kept as raw code): ").append(convReport.skipped.size()).append("\n");
            }
        }

        return new Result(scId, appName, sb.toString());
    }

    private static boolean generateBuildConfig(
            File javaDestRoot,
            String pkg,
            String appId,
            String buildType,
            String verCode,
            String verName,
            List<GradleProjectParser.BuildConfigField> fields
    ) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            File pkgDir = new File(javaDestRoot, pkg.replace('.', File.separatorChar));
            pkgDir.mkdirs();
            File target = new File(pkgDir, "BuildConfig.java");

            boolean isDebug = "debug".equalsIgnoreCase(buildType);
            int codeInt = 1;
            try {
                codeInt = Integer.parseInt(verCode);
            } catch (NumberFormatException ignored) {
            }

            StringBuilder java = new StringBuilder();
            java.append("package ").append(pkg).append(";\n\n");
            java.append("public final class BuildConfig {\n");
            java.append("    public static final boolean DEBUG = ").append(isDebug).append(";\n");
            java.append("    public static final String APPLICATION_ID = \"").append(escapeJava(appId)).append("\";\n");
            java.append("    public static final String BUILD_TYPE = \"").append(escapeJava(buildType)).append("\";\n");
            java.append("    public static final int VERSION_CODE = ").append(codeInt).append(";\n");
            java.append("    public static final String VERSION_NAME = \"").append(escapeJava(verName)).append("\";\n");

            if (fields != null) {
                for (GradleProjectParser.BuildConfigField f : fields) {
                    if (f.name.isEmpty()) continue;
                    String val = f.value;
                    if ("String".equals(f.type) && !(val.startsWith("\"") && val.endsWith("\""))) {
                        val = "\"" + escapeJava(val) + "\"";
                    }
                    java.append("    public static final ").append(f.type).append(" ")
                            .append(f.name).append(" = ").append(val).append(";\n");
                }
            }
            java.append("}\n");
            FileUtil.writeFile(target.getAbsolutePath(), java.toString());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String escapeJava(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static int promptChoiceBlocking(Activity activity, String title, String[] options) {
        final int[] result = new int[]{0};
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            if (activity.isFinishing()) {
                latch.countDown();
                return;
            }
            new MaterialAlertDialogBuilder(activity)
                    .setTitle(title)
                    .setItems(options, (d, which) -> {
                        result[0] = which;
                        latch.countDown();
                    })
                    .setCancelable(false)
                    .show();
        });
        try {
            latch.await();
        } catch (InterruptedException ignored) {
        }
        return result[0];
    }

    private static File downloadGitHubZip(Activity activity, String slug, String branch, String token) throws Exception {
        List<String> branchesToTry = new ArrayList<>();
        if (branch != null && !branch.isEmpty()) {
            branchesToTry.add(branch);
        } else {
            branchesToTry.add("main");
            branchesToTry.add("master");
        }
        File tempZip = new File(activity.getCacheDir(), "gh_clone_" + System.currentTimeMillis() + ".zip");
        String lastErr = "";
        for (String br : branchesToTry) {
            String apiZipUrl = "https://api.github.com/repos/" + slug + "/zipball/" + br;
            String codeloadUrl = "https://codeload.github.com/" + slug + "/zip/refs/heads/" + br;
            String targetUrl = (token != null && !token.isEmpty()) ? apiZipUrl : codeloadUrl;

            HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "SketchwarePro-GitImporter/2.0");
            if (token != null && !token.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + token);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(tempZip)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                }
                if (tempZip.length() > 0) return tempZip;
            } else {
                lastErr = "HTTP " + code + " (" + br + ")";
            }
        }
        throw new IllegalStateException("Failed to download repo ZIP: " + lastErr);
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

    private static final class SourceStats {
        boolean hasKt;
        boolean hasCompose;
        int count;
    }

    private static SourceStats copySources(File srcDir, File destRoot) throws Exception {
        SourceStats stats = new SourceStats();
        File[] list = srcDir.listFiles();
        if (list == null) return stats;
        for (File f : list) {
            if (f.isDirectory()) {
                File subDest = new File(destRoot, f.getName());
                subDest.mkdirs();
                SourceStats sub = copySources(f, subDest);
                stats.hasKt |= sub.hasKt;
                stats.hasCompose |= sub.hasCompose;
                stats.count += sub.count;
            } else {
                String n = f.getName().toLowerCase(Locale.US);
                if (n.endsWith(".kt")) {
                    stats.hasKt = true;
                    String content = FileUtil.readFile(f.getAbsolutePath());
                    if (content.contains("@Composable") || content.contains("androidx.compose.")) {
                        stats.hasCompose = true;
                    }
                }
                copyFile(f, new File(destRoot, f.getName()));
                stats.count++;
            }
        }
        return stats;
    }

    private static int copyDirCounting(File src, File dst) throws Exception {
        if (!src.isDirectory()) return 0;
        if (!dst.exists()) dst.mkdirs();
        File[] children = src.listFiles();
        if (children == null) return 0;
        int count = 0;
        for (File c : children) {
            if (c.isDirectory()) {
                count += copyDirCounting(c, new File(dst, c.getName()));
            } else {
                copyFile(c, new File(dst, c.getName()));
                count++;
            }
        }
        return count;
    }

    private static void copyFile(File src, File dst) throws Exception {
        File p = dst.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String computeRelativePath(File root, File child) {
        try {
            String r = root.getCanonicalPath();
            String c = child.getCanonicalPath();
            if (c.startsWith(r)) {
                String rel = c.substring(r.length()).replace('\\', '/');
                if (rel.startsWith("/")) rel = rel.substring(1);
                return rel;
            }
        } catch (Exception ignored) {
        }
        return "app";
    }

    private static String inferRepoName(String raw) {
        String s = raw.trim();
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        int idx = s.lastIndexOf('/');
        return idx >= 0 && idx + 1 < s.length() ? s.substring(idx + 1) : "ImportedApp";
    }

    private static String parseGitHubSlug(String raw) {
        String s = raw.trim();
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.contains("github.com/")) {
            s = s.substring(s.indexOf("github.com/") + "github.com/".length());
        }
        String[] parts = s.split("/");
        if (parts.length >= 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
            return parts[0] + "/" + parts[1];
        }
        return null;
    }

    private static String extractRegex(String text, String pattern) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = Pattern.compile(pattern).matcher(text);
        return m.find() && m.groupCount() >= 1 ? m.group(1).trim() : "";
    }

    private static String sanitizePkgPart(String s) {
        String clean = s.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
        return clean.isEmpty() ? "app" : clean;
    }

    private static void updateMsg(Handler main, Activity activity, AlertDialog dlg, String msg) {
        main.post(() -> {
            if (!activity.isFinishing() && dlg.isShowing()) dlg.setMessage(msg);
        });
    }

    private static void showSummaryDialog(Activity activity, String title, String summary) {
        if (activity.isFinishing()) return;
        ScrollView sv = new ScrollView(activity);
        TextView tv = new TextView(activity);
        int pad = dp(activity, 16);
        tv.setPadding(pad, pad, pad, pad);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextIsSelectable(true);
        tv.setText(summary);
        sv.addView(tv);
        new MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Done", null)
                .show();
    }

    private static boolean writeEncrypted(File file, String content) {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            byte[] key = "sketchwaresecure".getBytes(StandardCharsets.UTF_8);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(key));
            byte[] encrypted = cipher.doFinal(content.trim().getBytes(StandardCharsets.UTF_8));
            try (RandomAccessFile raf = new RandomAccessFile(file.getAbsolutePath(), "rw")) {
                raf.setLength(0);
                raf.write(encrypted);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
