package jadx.gui.plugins.apiscan;

import java.util.List;

/**
 * Code which java can load with plugin, but it is not shown and not scanned
 */
public class HiddenCode {

	public enum CheckStatus {
		FULL,
		DX_ENABLED,
		JAVA_INPUT_DISABLED,
		NOT_LOADED
	}

	private final List<String> files;
	private final CheckStatus status;

	HiddenCode(List<String> files, CheckStatus status) {
		this.files = files;
		this.status = status;
	}

	public List<String> getFiles() {
		return files;
	}

	public CheckStatus getStatus() {
		return status;
	}
}
