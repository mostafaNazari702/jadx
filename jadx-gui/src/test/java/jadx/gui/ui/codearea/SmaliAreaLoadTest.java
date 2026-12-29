package jadx.gui.ui.codearea;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;

import javax.swing.SwingUtilities;

import org.fife.ui.rtextarea.RTextScrollPane;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.utils.tasks.ITaskExecutor;
import jadx.gui.device.debugger.BreakpointManager;
import jadx.gui.device.debugger.DbgUtils;
import jadx.gui.jobs.BackgroundExecutor;
import jadx.gui.jobs.IBackgroundTask;
import jadx.gui.plugins.context.TestMainWindowShim;
import jadx.gui.treemodel.JClass;
import jadx.gui.ui.MainWindow;
import jadx.gui.ui.codearea.theme.EditorThemeManager;
import jadx.gui.ui.panel.ContentPanel;
import jadx.gui.ui.panel.ProgressPanel;

import static org.assertj.core.api.Assertions.assertThat;

class SmaliAreaLoadTest {
	@TempDir
	Path tempDir;

	private final Queue<IBackgroundTask> loadTasks = new ArrayDeque<>();
	private JadxDecompiler decompiler;
	private JClass cls;
	private SmaliArea area;

	@BeforeEach
	void init() throws Exception {
		Path smaliFile = tempDir.resolve("TestClass.smali");
		Files.writeString(smaliFile, ""
				+ ".class public LTestClass;\n"
				+ ".super Ljava/lang/Object;\n"
				+ ".method public static first()V\n"
				+ "    .registers 0\n"
				+ "    return-void\n"
				+ ".end method\n"
				+ ".method public static second()V\n"
				+ "    .registers 0\n"
				+ "    return-void\n"
				+ ".end method\n");
		JadxArgs args = new JadxArgs();
		args.setInputFile(smaliFile.toFile());
		args.setCodeNewLineStr("\n");
		decompiler = new JadxDecompiler(args);
		decompiler.load();
		cls = new JClass(decompiler.getClasses().get(0), null, null);
	}

	@AfterEach
	void close() {
		BreakpointManager.saveAndExit();
		DbgUtils.resetSmaliCache();
		decompiler.close();
	}

	@Test
	void secondLoadKeepsBreakpoints() throws Exception {
		setBreakpoint();
		openBytecodeArea();
		area.load();
		assertThat(loadTasks).hasSize(2);

		runNextLoad();
		assertThat(BreakpointManager.getPositions(cls)).hasSize(1);
		runNextLoad();
		assertThat(BreakpointManager.getPositions(cls)).hasSize(1);
	}

	@Test
	void debuggerJumpWaitsForLoad() throws Exception {
		openBytecodeArea();
		int pos = methodPos("second()V");
		SwingUtilities.invokeAndWait(() -> area.scrollToDebugPos(pos));
		assertThat(area.getCaretPosition()).isEqualTo(0);

		runNextLoad();
		assertThat(area.getCaretPosition()).isEqualTo(pos);
	}

	@Test
	void lastDebuggerJumpWins() throws Exception {
		openBytecodeArea();
		area.load();
		int first = methodPos("first()V");
		int second = methodPos("second()V");
		SwingUtilities.invokeAndWait(() -> area.scrollToDebugPos(first));
		runNextLoad();
		SwingUtilities.invokeAndWait(() -> area.scrollToDebugPos(second));
		runNextLoad();
		assertThat(area.getCaretPosition()).isEqualTo(second);
	}

	@Test
	void closeBeforeLoad() throws Exception {
		openBytecodeArea();
		SwingUtilities.invokeAndWait(() -> {
			area.scrollToDebugPos(1);
			area.dispose();
		});
		runNextLoad();
		assertThat(area.isLoaded()).isFalse();
	}

	private void setBreakpoint() {
		int line = 0;
		while (!BreakpointManager.set(cls, line)) {
			line++;
			assertThat(line).isLessThan(100);
		}
		assertThat(BreakpointManager.getPositions(cls)).hasSize(1);
	}

	private int methodPos(String shortId) {
		int pos = DbgUtils.getSmaliCode(cls.getCls().getClassNode()).indexOf(shortId);
		assertThat(pos).isPositive();
		return pos;
	}

	private void openBytecodeArea() throws Exception {
		MainWindow mainWindow = buildMainWindow();
		ContentPanel contentPanel = new ContentPanel(null, cls) {
			private static final long serialVersionUID = 1L;

			@Override
			public void loadSettings() {
			}

			@Override
			public MainWindow getMainWindow() {
				return mainWindow;
			}
		};
		area = new SmaliArea(contentPanel, cls, true);
		new RTextScrollPane(area); // breakpoints need a gutter
	}

	private void runNextLoad() throws Exception {
		IBackgroundTask task = loadTasks.remove();
		ITaskExecutor executor = task.scheduleTasks();
		executor.execute();
		executor.awaitTermination();
		SwingUtilities.invokeAndWait(() -> task.onFinish(null));
		TestMainWindowShim.waitForUiThread();
	}

	private MainWindow buildMainWindow() throws Exception {
		MainWindow mainWindow = TestMainWindowShim.build();
		EditorThemeManager themeManager = new EditorThemeManager(mainWindow.getSettings());
		themeManager.setTheme("RSTA:default");
		setField(mainWindow, "editorThemeManager", themeManager);
		setField(mainWindow, "backgroundExecutor",
				new BackgroundExecutor(mainWindow.getSettings(), new ProgressPanel(mainWindow, false)) {
					@Override
					public void execute(IBackgroundTask task) {
						loadTasks.add(task);
					}
				});
		return mainWindow;
	}

	private static void setField(MainWindow mainWindow, String name, Object value) throws Exception {
		Field field = MainWindow.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(mainWindow, value);
	}
}
