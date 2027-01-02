package jadx.gui.utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jadx.cli.plugins.JadxFilesGetter;
import jadx.commons.app.JadxSystemInfo;
import jadx.core.utils.files.FileUtils;

import static org.assertj.core.api.Assertions.assertThat;

public class DesktopEntryUtilsTest {
	private static final String LAUNCH_SCRIPT_PROPERTY = "jadx.launchScript.path";

	@TempDir
	Path testDir;

	@BeforeEach
	public void setUp() {
		System.setProperty(LAUNCH_SCRIPT_PROPERTY, "/opt/jadx/bin/jadx-gui");
	}

	@AfterEach
	public void tearDown() {
		System.clearProperty(LAUNCH_SCRIPT_PROPERTY);
		// other tests need an existing temp dir
		FileUtils.updateTempRootDir(JadxFilesGetter.INSTANCE.getTempDir());
	}

	@Test
	public void createAfterProjectClose() throws IOException {
		Path desktopMenuCommand = buildCopyCommand("xdg-desktop-menu", 2);
		Path iconResourceCommand = buildCopyCommand("xdg-icon-resource", 5);

		// project close removes shared temp dir
		FileUtils.deleteDir(FileUtils.updateTempRootDir(testDir.resolve("tmp")));

		assertThat(DesktopEntryUtils.createDesktopEntry(desktopMenuCommand, iconResourceCommand)).isTrue();
		assertThat(testDir.resolve("jadx-gui.desktop")).content().contains("Exec=/opt/jadx/bin/jadx-gui %f");
		assertThat(testDir.resolve("16.png")).isNotEmptyFile();
		assertThat(testDir.resolve("256.png")).isNotEmptyFile();
	}

	/**
	 * Replacement for xdg command: copy file from argument into test dir
	 */
	private Path buildCopyCommand(String name, int fileArg) throws IOException {
		Path script;
		if (JadxSystemInfo.IS_WINDOWS) {
			script = testDir.resolve(name + ".cmd");
			Files.writeString(script, "@copy /y %" + fileArg + " \"%~dp0\" >nul\r\n");
		} else {
			script = testDir.resolve(name);
			Files.writeString(script, "#!/bin/sh\ncp \"$" + fileArg + "\" \"$(dirname \"$0\")\"\n");
			assertThat(script.toFile().setExecutable(true)).isTrue();
		}
		return script;
	}
}
