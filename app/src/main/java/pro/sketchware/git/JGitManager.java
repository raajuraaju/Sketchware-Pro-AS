package pro.sketchware.git;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import a.a.a.yq;
import pro.sketchware.utility.FileUtil;
import pro.sketchware.utility.SketchwareUtil;

/**
 * Full JGit-backed Git client for Sketchware Pro projects.
 * <p>
 * Keeps a persistent Git repository under {@code .sketchware/data/<scId>/git/} so cloned
 * projects preserve full commit history, branches, remotes, pull, diff, commit, and push
 * just like Android Studio.
 */
public final class JGitManager {

    private static final String PREFS = "sw_github_sync";
    private static final String GIT_META_PREF_PREFIX = "git_module_rel_";

    public interface ProgressListener {
        void onProgress(String message);
    }

    public static final class RepoStatus {
        public final String branch;
        public final String remoteUrl;
        public final List<String> modified = new ArrayList<>();
        public final List<String> added = new ArrayList<>();
        public final List<String> removed = new ArrayList<>();
        public final List<String> untracked = new ArrayList<>();

        RepoStatus(String branch, String remoteUrl) {
            this.branch = branch;
            this.remoteUrl = remoteUrl;
        }

        public boolean isClean() {
            return modified.isEmpty() && added.isEmpty() && removed.isEmpty() && untracked.isEmpty();
        }
    }

    public static final class CommitSummary {
        public final String shortId;
        public final String message;
        public final String author;
        public final String date;

        CommitSummary(String shortId, String message, String author, String date) {
            this.shortId = shortId;
            this.message = message;
            this.author = author;
            this.date = date;
        }
    }

    private JGitManager() {
    }

    public static File getRepoDir(String scId) {
        return new File(Environment.getExternalStorageDirectory(), ".sketchware/data/" + scId + "/git");
    }

    public static boolean hasGitRepo(String scId) {
        return scId != null && new File(getRepoDir(scId), ".git").isDirectory();
    }

    public static void saveModuleRelativePath(Context context, String scId, String relModulePath) {
        if (context == null || scId == null) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(GIT_META_PREF_PREFIX + scId, relModulePath != null ? relModulePath : "app")
                .apply();
    }

    public static String getModuleRelativePath(Context context, String scId) {
        if (context == null || scId == null) return "app";
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(GIT_META_PREF_PREFIX + scId, "app");
    }

    /**
     * Performs a real {@code git clone} with history and branches into {@code targetDir}.
     */
    public static void cloneRepository(
            String repoUrlOrSlug,
            String branch,
            String token,
            File targetDir,
            ProgressListener listener
    ) throws Exception {
        String cloneUrl = normalizeCloneUrl(repoUrlOrSlug);
        if (cloneUrl == null) {
            throw new IllegalArgumentException("Invalid repository URL or owner/repo: " + repoUrlOrSlug);
        }
        if (targetDir.exists()) {
            FileUtil.deleteFile(targetDir.getAbsolutePath());
        }
        targetDir.mkdirs();

        CloneCommand cmd = Git.cloneRepository()
                .setURI(cloneUrl)
                .setDirectory(targetDir)
                .setCloneSubmodules(false)
                .setTimeout(60)
                .setProgressMonitor(new ProgressMonitor() {
                    private String currentTask = "Cloning";
                    private int totalWork = 0;
                    private int completed = 0;

                    @Override
                    public void start(int totalTasks) {
                    }

                    @Override
                    public void beginTask(String title, int totalWork) {
                        this.currentTask = title != null ? title : "Cloning";
                        this.totalWork = totalWork;
                        this.completed = 0;
                        if (listener != null) listener.onProgress("Git: " + currentTask + "...");
                    }

                    @Override
                    public void update(int completed) {
                        this.completed += completed;
                        if (listener != null && totalWork > 0 && (this.completed % Math.max(1, totalWork / 5) == 0 || this.completed >= totalWork)) {
                            int pct = Math.min(100, (int) ((this.completed * 100L) / totalWork));
                            listener.onProgress("Git: " + currentTask + " (" + pct + "%)");
                        }
                    }

                    @Override
                    public void endTask() {
                    }

                    @Override
                    public boolean isCancelled() {
                        return false;
                    }

                    @Override
                    public void showDuration(boolean enabled) {
                    }
                });

        if (branch != null && !branch.isEmpty()) {
            cmd.setBranch(branch);
        }
        if (token != null && !token.isEmpty()) {
            cmd.setCredentialsProvider(new UsernamePasswordCredentialsProvider(token, ""));
        }

        try (Git git = cmd.call()) {
            // Successfully cloned with full .git history
        }
    }

    /**
     * Moves a cloned repo directory into {@code .sketchware/data/<scId>/git/}.
     */
    public static boolean attachRepoToProject(File clonedDir, String scId) {
        if (clonedDir == null || !new File(clonedDir, ".git").isDirectory() || scId == null) {
            return false;
        }
        File dest = getRepoDir(scId);
        if (dest.exists()) FileUtil.deleteFile(dest.getAbsolutePath());
        if (dest.getParentFile() != null) dest.getParentFile().mkdirs();
        if (clonedDir.renameTo(dest)) {
            return true;
        }
        try {
            copyDir(clonedDir, dest);
            FileUtil.deleteFile(clonedDir.getAbsolutePath());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static RepoStatus getStatus(String scId) throws Exception {
        try (Git git = Git.open(getRepoDir(scId))) {
            Repository repo = git.getRepository();
            String branch = repo.getBranch();
            String remote = repo.getConfig().getString("remote", "origin", "url");
            RepoStatus rs = new RepoStatus(branch != null ? branch : "(detached)", remote != null ? remote : "");
            Status st = git.status().call();
            rs.modified.addAll(st.getModified());
            rs.modified.addAll(st.getChanged());
            rs.added.addAll(st.getAdded());
            rs.removed.addAll(st.getRemoved());
            rs.removed.addAll(st.getMissing());
            rs.untracked.addAll(st.getUntracked());
            return rs;
        }
    }

    public static List<CommitSummary> getLog(String scId, int maxCount) throws Exception {
        List<CommitSummary> commits = new ArrayList<>();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        try (Git git = Git.open(getRepoDir(scId))) {
            Iterable<RevCommit> log = git.log().setMaxCount(Math.max(1, maxCount)).call();
            for (RevCommit c : log) {
                String shortId = c.getName().substring(0, Math.min(7, c.getName().length()));
                String msg = c.getShortMessage();
                String author = c.getAuthorIdent() != null ? c.getAuthorIdent().getName() : "";
                String date = sdf.format(new Date(c.getCommitTime() * 1000L));
                commits.add(new CommitSummary(shortId, msg, author, date));
            }
        }
        return commits;
    }

    public static String getDiff(String scId) throws Exception {
        try (Git git = Git.open(getRepoDir(scId));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            // Check working tree diff first
            List<DiffEntry> workDiff = git.diff().setOutputStream(out).call();
            if (!workDiff.isEmpty() && out.size() > 0) {
                return truncateDiff(out.toString(StandardCharsets.UTF_8.name()));
            }
            // Otherwise show diff of the latest commit against its parent
            Repository repo = git.getRepository();
            ObjectId headId = repo.resolve("HEAD");
            if (headId == null) return "(No commits yet)";
            try (RevWalk walk = new RevWalk(repo);
                 ObjectReader reader = repo.newObjectReader();
                 DiffFormatter df = new DiffFormatter(out)) {
                RevCommit head = walk.parseCommit(headId);
                if (head.getParentCount() == 0) {
                    return "(Initial commit: " + head.getShortMessage() + ")";
                }
                RevCommit parent = walk.parseCommit(head.getParent(0).getId());
                CanonicalTreeParser oldTree = new CanonicalTreeParser();
                oldTree.reset(reader, parent.getTree().getId());
                CanonicalTreeParser newTree = new CanonicalTreeParser();
                newTree.reset(reader, head.getTree().getId());
                df.setRepository(repo);
                df.format(oldTree, newTree);
                return truncateDiff("Latest commit (" + head.getName().substring(0, 7) + ": "
                        + head.getShortMessage() + ")\n\n" + out.toString(StandardCharsets.UTF_8.name()));
            }
        }
    }

    public static List<String> listBranches(String scId) throws Exception {
        List<String> branches = new ArrayList<>();
        try (Git git = Git.open(getRepoDir(scId))) {
            for (Ref ref : git.branchList().call()) {
                branches.add(Repository.shortenRefName(ref.getName()));
            }
        }
        return branches;
    }

    public static void checkoutBranch(Context context, String scId, String branchName) throws Exception {
        try (Git git = Git.open(getRepoDir(scId))) {
            boolean existsLocal = false;
            for (Ref ref : git.branchList().call()) {
                if (Repository.shortenRefName(ref.getName()).equals(branchName)) {
                    existsLocal = true;
                    break;
                }
            }
            if (existsLocal) {
                git.checkout().setName(branchName).call();
            } else {
                git.checkout()
                        .setCreateBranch(true)
                        .setName(branchName)
                        .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.TRACK)
                        .setStartPoint("origin/" + branchName)
                        .call();
            }
        }
        syncGitWorkTreeToProject(context, scId);
    }

    public static String pull(Context context, String scId, String token) throws Exception {
        try (Git git = Git.open(getRepoDir(scId))) {
            var cmd = git.pull().setTimeout(60);
            if (token != null && !token.isEmpty()) {
                cmd.setCredentialsProvider(new UsernamePasswordCredentialsProvider(token, ""));
            }
            PullResult result = cmd.call();
            syncGitWorkTreeToProject(context, scId);
            if (result.isSuccessful()) {
                return "Pull succeeded (" + (result.getMergeResult() != null
                        ? result.getMergeResult().getMergeStatus() : "up to date") + ")";
            } else {
                return "Pull finished with conflicts/status: " + result;
            }
        }
    }

    public static String commitAndPush(
            Context context,
            String scId,
            String message,
            String authorName,
            String authorEmail,
            String token
    ) throws Exception {
        // First sync edited project files back into the cloned git working tree
        syncProjectToGitWorkTree(context, scId);

        try (Git git = Git.open(getRepoDir(scId))) {
            git.add().addFilepattern(".").call();
            Status st = git.status().call();
            boolean hasChanges = !st.getAdded().isEmpty() || !st.getChanged().isEmpty()
                    || !st.getRemoved().isEmpty() || !st.getModified().isEmpty()
                    || !st.getMissing().isEmpty();
            String committedSha = "";
            if (hasChanges) {
                RevCommit commit = git.commit()
                        .setAll(true)
                        .setMessage(message)
                        .setAuthor(authorName, authorEmail)
                        .call();
                committedSha = commit.getName().substring(0, 7);
            }

            if (token != null && !token.isEmpty()) {
                Iterable<PushResult> results = git.push()
                        .setTimeout(60)
                        .setCredentialsProvider(new UsernamePasswordCredentialsProvider(token, ""))
                        .call();
                StringBuilder summary = new StringBuilder();
                if (!committedSha.isEmpty()) {
                    summary.append("Committed ").append(committedSha).append("\n");
                }
                for (PushResult pr : results) {
                    for (RemoteRefUpdate u : pr.getRemoteUpdates()) {
                        summary.append(u.getRemoteName()).append(": ").append(u.getStatus()).append("\n");
                    }
                }
                return summary.toString().trim();
            }
            return committedSha.isEmpty() ? "Nothing to commit." : "Committed locally: " + committedSha;
        }
    }

    /**
     * Copies updated files from the project's {@code files/java}, {@code files/resource},
     * {@code files/assets}, and {@code files/native_libs} into the cloned Git repo working tree.
     */
    public static void syncProjectToGitWorkTree(Context context, String scId) throws Exception {
        File repoDir = getRepoDir(scId);
        if (!new File(repoDir, ".git").isDirectory()) return;
        String relMod = getModuleRelativePath(context, scId);
        File srcMain = new File(repoDir, relMod.isEmpty() ? "src/main" : relMod + "/src/main");
        if (!srcMain.isDirectory()) return;

        File dataFiles = new File(Environment.getExternalStorageDirectory(), ".sketchware/data/" + scId + "/files");
        File projJava = new File(dataFiles, "java");
        File projRes = new File(dataFiles, "resource");
        File projAssets = new File(dataFiles, "assets");
        File projNative = new File(dataFiles, "native_libs");

        if (projJava.isDirectory()) {
            // Copy .kt back into kotlin/ if kotlin/ exists, else java/
            File ktDest = new File(srcMain, "kotlin");
            File javaDest = new File(srcMain, "java");
            copySourcesByExt(projJava, javaDest, ktDest.isDirectory() ? ktDest : javaDest);
        }
        if (projRes.isDirectory()) copyDir(projRes, new File(srcMain, "res"));
        if (projAssets.isDirectory()) copyDir(projAssets, new File(srcMain, "assets"));
        if (projNative.isDirectory()) copyDir(projNative, new File(srcMain, "jniLibs"));

        File customManifest = new File(Environment.getExternalStorageDirectory(), ".sketchware/data/" + scId + "/AndroidManifest.xml");
        if (customManifest.isFile()) {
            copyFile(customManifest, new File(srcMain, "AndroidManifest.xml"));
        }
    }

    /**
     * Copies updated files from the cloned Git repo working tree back into the Sketchware project.
     */
    public static void syncGitWorkTreeToProject(Context context, String scId) throws Exception {
        File repoDir = getRepoDir(scId);
        if (!new File(repoDir, ".git").isDirectory()) return;
        String relMod = getModuleRelativePath(context, scId);
        File srcMain = new File(repoDir, relMod.isEmpty() ? "src/main" : relMod + "/src/main");
        if (!srcMain.isDirectory()) return;

        File dataDir = new File(Environment.getExternalStorageDirectory(), ".sketchware/data/" + scId);
        File filesDir = new File(dataDir, "files");
        if (new File(srcMain, "java").isDirectory()) copyDir(new File(srcMain, "java"), new File(filesDir, "java"));
        if (new File(srcMain, "kotlin").isDirectory()) copyDir(new File(srcMain, "kotlin"), new File(filesDir, "java"));
        if (new File(srcMain, "res").isDirectory()) copyDir(new File(srcMain, "res"), new File(filesDir, "resource"));
        if (new File(srcMain, "assets").isDirectory()) copyDir(new File(srcMain, "assets"), new File(filesDir, "assets"));
        if (new File(srcMain, "jniLibs").isDirectory()) copyDir(new File(srcMain, "jniLibs"), new File(filesDir, "native_libs"));
        File manifest = new File(srcMain, "AndroidManifest.xml");
        if (manifest.isFile()) copyFile(manifest, new File(dataDir, "AndroidManifest.xml"));
    }

    /**
     * Opens the unified Git panel dialog from {@code DesignActivity}.
     * Shows real JGit actions if this project has a {@code .git} repository, plus the
     * 1-click GitHub API Gradle export push.
     */
    public static void showGitPanelDialog(Activity activity, String scId, yq workspace) {
        if (activity == null || activity.isFinishing() || scId == null) return;
        if (!hasGitRepo(scId)) {
            GitHubSyncManager.showPushDialog(activity, scId, workspace);
            return;
        }

        String[] actions = new String[]{
                "Status & Changes",
                "Commit History (Log)",
                "View Diff",
                "Pull from Remote",
                "Commit & Push (JGit)",
                "Switch Branch",
                "1-Click Gradle Export Push (GitHub API)"
        };

        new MaterialAlertDialogBuilder(activity)
                .setTitle("Git & GitHub")
                .setItems(actions, (d, which) -> {
                    switch (which) {
                        case 0 -> showStatusAsync(activity, scId);
                        case 1 -> showLogAsync(activity, scId);
                        case 2 -> showDiffAsync(activity, scId);
                        case 3 -> runPullAsync(activity, scId);
                        case 4 -> showCommitPushDialog(activity, scId);
                        case 5 -> showBranchSwitcherAsync(activity, scId);
                        case 6 -> GitHubSyncManager.showPushDialog(activity, scId, workspace);
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static void showStatusAsync(Activity activity, String scId) {
        runWithProgress(activity, "Checking Git Status", () -> {
            syncProjectToGitWorkTree(activity, scId);
            RepoStatus st = getStatus(scId);
            StringBuilder sb = new StringBuilder();
            sb.append("Branch: ").append(st.branch).append("\n");
            if (!st.remoteUrl.isEmpty()) sb.append("Remote: ").append(st.remoteUrl).append("\n");
            sb.append("\n");
            if (st.isClean()) {
                sb.append("Working tree clean.");
            } else {
                appendList(sb, "Modified", st.modified);
                appendList(sb, "Added", st.added);
                appendList(sb, "Removed", st.removed);
                appendList(sb, "Untracked", st.untracked);
            }
            return sb.toString();
        }, text -> showMonospaceDialog(activity, "Git Status", text));
    }

    private static void showLogAsync(Activity activity, String scId) {
        runWithProgress(activity, "Loading History", () -> {
            List<CommitSummary> commits = getLog(scId, 30);
            if (commits.isEmpty()) return "(No commits)";
            StringBuilder sb = new StringBuilder();
            for (CommitSummary c : commits) {
                sb.append(c.shortId).append("  ").append(c.date).append("  ").append(c.author).append("\n")
                        .append("    ").append(c.message).append("\n\n");
            }
            return sb.toString().trim();
        }, text -> showMonospaceDialog(activity, "Commit History", text));
    }

    private static void showDiffAsync(Activity activity, String scId) {
        runWithProgress(activity, "Computing Diff", () -> {
            syncProjectToGitWorkTree(activity, scId);
            return getDiff(scId);
        }, text -> showMonospaceDialog(activity, "Git Diff", text));
    }

    private static void runPullAsync(Activity activity, String scId) {
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String token = prefs.getString("pat", "");
        runWithProgress(activity, "Pulling from Remote",
                () -> pull(activity, scId, token),
                msg -> showMonospaceDialog(activity, "Git Pull", msg));
    }

    private static void showCommitPushDialog(Activity activity, String scId) {
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int pad = dp(activity, 18);
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, dp(activity, 8), pad, 0);

        EditText etMsg = new EditText(activity);
        etMsg.setHint("Commit message");
        etMsg.setSingleLine(true);
        layout.addView(etMsg);

        EditText etName = new EditText(activity);
        etName.setHint("Author name");
        etName.setSingleLine(true);
        etName.setText(prefs.getString("git_author_name", "Sketchware Pro"));
        layout.addView(etName);

        EditText etEmail = new EditText(activity);
        etEmail.setHint("Author email");
        etEmail.setSingleLine(true);
        etEmail.setText(prefs.getString("git_author_email", "dev@sketchware.pro"));
        layout.addView(etEmail);

        EditText etToken = new EditText(activity);
        etToken.setHint("GitHub Token (leave empty to commit locally only)");
        etToken.setSingleLine(true);
        etToken.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etToken.setText(prefs.getString("pat", ""));
        layout.addView(etToken);

        new MaterialAlertDialogBuilder(activity)
                .setTitle("Commit & Push")
                .setView(layout)
                .setPositiveButton("Commit", (d, w) -> {
                    String msg = etMsg.getText().toString().trim();
                    if (msg.isEmpty()) msg = "Update from Sketchware Pro";
                    String name = etName.getText().toString().trim();
                    if (name.isEmpty()) name = "Sketchware Pro";
                    String email = etEmail.getText().toString().trim();
                    if (email.isEmpty()) email = "dev@sketchware.pro";
                    String token = etToken.getText().toString().trim();
                    prefs.edit()
                            .putString("git_author_name", name)
                            .putString("git_author_email", email)
                            .putString("pat", token)
                            .apply();
                    final String fMsg = msg, fName = name, fEmail = email, fToken = token;
                    runWithProgress(activity, "Committing & Pushing",
                            () -> commitAndPush(activity, scId, fMsg, fName, fEmail, fToken),
                            res -> showMonospaceDialog(activity, "Git Result", res));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void showBranchSwitcherAsync(Activity activity, String scId) {
        runWithProgress(activity, "Loading Branches",
                () -> listBranches(scId),
                branches -> {
                    if (branches.isEmpty()) {
                        SketchwareUtil.toast("No branches found");
                        return;
                    }
                    String[] items = branches.toArray(new String[0]);
                    new MaterialAlertDialogBuilder(activity)
                            .setTitle("Switch Branch")
                            .setItems(items, (d, which) -> runWithProgress(
                                    activity,
                                    "Switching to " + items[which],
                                    () -> {
                                        checkoutBranch(activity, scId, items[which]);
                                        return "Switched to branch: " + items[which];
                                    },
                                    SketchwareUtil::toast
                            ))
                            .setNegativeButton("Cancel", null)
                            .show();
                });
    }

    private interface BgTask<T> {
        T run() throws Exception;
    }

    private interface UiCallback<T> {
        void onDone(T result);
    }

    private static <T> void runWithProgress(Activity activity, String title, BgTask<T> task, UiCallback<T> cb) {
        AlertDialog dlg = new MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setMessage("Working...")
                .setCancelable(false)
                .show();
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            try {
                T result = task.run();
                main.post(() -> {
                    if (!activity.isFinishing() && dlg.isShowing()) dlg.dismiss();
                    cb.onDone(result);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (!activity.isFinishing() && dlg.isShowing()) dlg.dismiss();
                    new MaterialAlertDialogBuilder(activity)
                            .setTitle("Git Error")
                            .setMessage(e.getMessage() != null ? e.getMessage() : e.toString())
                            .setPositiveButton("OK", null)
                            .show();
                });
            }
        }).start();
    }

    private static void showMonospaceDialog(Activity activity, String title, String content) {
        if (activity.isFinishing()) return;
        ScrollView sv = new ScrollView(activity);
        TextView tv = new TextView(activity);
        int pad = dp(activity, 16);
        tv.setPadding(pad, pad, pad, pad);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextIsSelectable(true);
        tv.setText(content);
        sv.addView(tv);
        new MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Close", null)
                .show();
    }

    private static void appendList(StringBuilder sb, String label, List<String> items) {
        if (items.isEmpty()) return;
        sb.append(label).append(" (").append(items.size()).append("):\n");
        int limit = Math.min(40, items.size());
        for (int i = 0; i < limit; i++) {
            sb.append("  • ").append(items.get(i)).append("\n");
        }
        if (items.size() > limit) sb.append("  ... and ").append(items.size() - limit).append(" more\n");
        sb.append("\n");
    }

    private static String truncateDiff(String diff) {
        int max = 40000;
        if (diff.length() <= max) return diff;
        return diff.substring(0, max) + "\n\n... (diff truncated at 40 KB)";
    }

    public static String normalizeCloneUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (s.startsWith("https://") || s.startsWith("http://")) {
            return s.endsWith(".git") ? s : s + ".git";
        }
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".git")) s = s.substring(0, s.length() - 4);
        String[] parts = s.split("/");
        if (parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
            return "https://github.com/" + parts[0] + "/" + parts[1] + ".git";
        }
        return null;
    }

    private static void copySourcesByExt(File src, File javaDest, File ktDest) throws Exception {
        File[] list = src.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                copySourcesByExt(f, new File(javaDest, f.getName()), new File(ktDest, f.getName()));
            } else {
                File target = f.getName().toLowerCase(Locale.US).endsWith(".kt") ? ktDest : javaDest;
                copyFile(f, new File(target, f.getName()));
            }
        }
    }

    private static void copyDir(File src, File dst) throws Exception {
        if (!src.isDirectory()) return;
        if (!dst.exists()) dst.mkdirs();
        File[] children = src.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isDirectory()) {
                copyDir(c, new File(dst, c.getName()));
            } else {
                copyFile(c, new File(dst, c.getName()));
            }
        }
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

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
