package pro.sketchware.git;

import android.content.Context;

import com.besome.sketch.beans.BlockBean;
import com.besome.sketch.beans.ProjectFileBean;
import com.besome.sketch.beans.ViewBean;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.stmt.Statement;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import a.a.a.eC;
import a.a.a.hC;
import a.a.a.jC;
import pro.sketchware.mcp.JavaToBlockConverter;
import pro.sketchware.tools.ViewBeanParser;
import pro.sketchware.utility.FileUtil;

/**
 * Best-effort converter that turns imported Android Studio {@code res/layout/*.xml} layouts
 * and {@code *.java} Activity classes into visual Sketchware Pro {@code file}, {@code view},
 * and {@code logic} entries using {@link ViewBeanParser} and {@link JavaToBlockConverter}.
 * <p>
 * Raw source and XML files are always kept untouched as fallback so complex Compose / custom
 * View projects still compile cleanly.
 */
public final class VisualProjectConverter {

    public static final class ConversionReport {
        public int layoutsConverted;
        public int activitiesConverted;
        public int viewBeansCreated;
        public int blocksCreated;
        public int moreBlocksCreated;
        public final List<String> skipped = new ArrayList<>();
    }

    private VisualProjectConverter() {
    }

    public static ConversionReport convert(Context context, String scId, File resDir, File javaRoot) {
        ConversionReport report = new ConversionReport();
        if (scId == null) return report;

        try {
            // Load fresh managers for this scId
            hC fileMgr = jC.b(scId, false);
            eC viewLogicMgr = jC.a(scId, false);

            Set<String> registeredXmlNames = new HashSet<>();
            for (ProjectFileBean existing : fileMgr.b()) {
                registeredXmlNames.add(existing.getXmlName());
            }

            // 1. Convert XML layouts in res/layout/ via ViewBeanParser
            File layoutDir = resDir != null ? new File(resDir, "layout") : null;
            if (layoutDir != null && layoutDir.isDirectory()) {
                File[] xmlFiles = layoutDir.listFiles();
                if (xmlFiles != null) {
                    for (File xmlFile : xmlFiles) {
                        if (!xmlFile.isFile() || !xmlFile.getName().toLowerCase(Locale.US).endsWith(".xml")) {
                            continue;
                        }
                        String xmlName = xmlFile.getName();
                        String baseName = xmlName.substring(0, xmlName.length() - 4);
                        try {
                            String xmlText = FileUtil.readFile(xmlFile.getAbsolutePath());
                            ViewBeanParser parser = new ViewBeanParser(xmlText);
                            parser.setSkipRoot(true);
                            ArrayList<ViewBean> parsedViews = parser.parse();
                            if (parsedViews == null) parsedViews = new ArrayList<>();

                            // Choose main.xml / activity_* as Activity, others as CustomView
                            boolean isActivityLayout = baseName.equals("main")
                                    || baseName.startsWith("activity_");
                            int fileType = isActivityLayout
                                    ? ProjectFileBean.PROJECT_FILE_TYPE_ACTIVITY
                                    : ProjectFileBean.PROJECT_FILE_TYPE_CUSTOM_VIEW;

                            if (!registeredXmlNames.contains(xmlName)) {
                                fileMgr.a(new ProjectFileBean(fileType, baseName));
                                registeredXmlNames.add(xmlName);
                            }
                            viewLogicMgr.c.put(xmlName, parsedViews);
                            report.layoutsConverted++;
                            report.viewBeansCreated += parsedViews.size();
                        } catch (Exception e) {
                            report.skipped.add("layout/" + xmlName + ": " + safeMsg(e));
                        }
                    }
                }
            }

            // 2. Convert Java Activity classes -> Logic blocks via JavaToBlockConverter
            if (javaRoot != null && javaRoot.isDirectory()) {
                ParserConfiguration cfg = new ParserConfiguration();
                cfg.setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17);
                JavaParser jp = new JavaParser(cfg);

                List<File> javaFiles = new ArrayList<>();
                collectJavaFiles(javaRoot, javaFiles);

                for (File jf : javaFiles) {
                    try {
                        String src = FileUtil.readFile(jf.getAbsolutePath());
                        if (!looksLikeActivity(src)) continue;

                        ParseResult<CompilationUnit> res = jp.parse(src);
                        if (!res.isSuccessful() || !res.getResult().isPresent()) {
                            report.skipped.add(jf.getName() + ": parse failed");
                            continue;
                        }
                        CompilationUnit cu = res.getResult().get();
                        String className = jf.getName().endsWith(".java")
                                ? jf.getName().substring(0, jf.getName().length() - 5)
                                : jf.getName();
                        String javaName = className + ".java";

                        // Extract onCreate body statements (skipping super.onCreate & setContentView)
                        StringBuilder onCreateBody = new StringBuilder();
                        StringBuilder helperMethods = new StringBuilder();
                        for (MethodDeclaration md : cu.findAll(MethodDeclaration.class)) {
                            if (!md.getBody().isPresent()) continue;
                            String mName = md.getNameAsString();
                            if ("onCreate".equals(mName)) {
                                for (Statement st : md.getBody().get().getStatements()) {
                                    String s = st.toString().trim();
                                    if (s.startsWith("super.onCreate(") || s.startsWith("setContentView(")) {
                                        continue;
                                    }
                                    onCreateBody.append(s).append("\n");
                                }
                            } else if (!"onCreateOptionsMenu".equals(mName)
                                    && !"onOptionsItemSelected".equals(mName)) {
                                helperMethods.append(md.toString()).append("\n");
                            }
                        }

                        if (onCreateBody.length() == 0 && helperMethods.length() == 0) {
                            continue;
                        }

                        // Ensure activity entry exists in fileMgr
                        if (fileMgr.b(javaName) == null) {
                            String layoutGuess = toSnakeCase(className.replace("Activity", ""));
                            if (layoutGuess.isEmpty()) layoutGuess = "main";
                            fileMgr.a(new ProjectFileBean(ProjectFileBean.PROJECT_FILE_TYPE_ACTIVITY, layoutGuess));
                        }

                        List<String> createdMoreBlocks = new ArrayList<>();
                        JavaToBlockConverter converter = new JavaToBlockConverter(10);
                        if (onCreateBody.length() > 0) {
                            ArrayList<BlockBean> blocks = converter.convertJavaChunk(
                                    onCreateBody.toString(), scId, javaName, createdMoreBlocks
                            );
                            if (!blocks.isEmpty()) {
                                viewLogicMgr.a(javaName, "onCreate_initializeLogic", blocks);
                                report.blocksCreated += blocks.size();
                            }
                        }
                        if (helperMethods.length() > 0) {
                            converter.convertJavaChunk(
                                    helperMethods.toString(), scId, javaName, createdMoreBlocks
                            );
                        }
                        report.moreBlocksCreated += createdMoreBlocks.size();
                        report.activitiesConverted++;
                    } catch (Exception e) {
                        report.skipped.add(jf.getName() + ": " + safeMsg(e));
                    }
                }
            }

            // 3. Persist file, view, and logic to .sketchware/data/<scId>/
            fileMgr.m();
            viewLogicMgr.j();
        } catch (Exception e) {
            report.skipped.add("Visual conversion: " + safeMsg(e));
        }

        return report;
    }

    private static boolean looksLikeActivity(String src) {
        if (src == null || src.isEmpty()) return false;
        return src.contains("extends AppCompatActivity")
                || src.contains("extends Activity")
                || src.contains("extends ComponentActivity")
                || src.contains("extends FragmentActivity");
    }

    private static void collectJavaFiles(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                collectJavaFiles(f, out);
            } else if (f.getName().endsWith(".java")) {
                out.add(f);
            }
        }
    }

    private static String toSnakeCase(String name) {
        if (name == null || name.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) sb.append('_');
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String safeMsg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
