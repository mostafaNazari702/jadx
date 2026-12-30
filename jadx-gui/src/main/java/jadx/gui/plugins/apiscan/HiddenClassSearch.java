package jadx.gui.plugins.apiscan;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jadx.core.dex.instructions.args.ArgType;
import jadx.core.dex.nodes.RootNode;
import jadx.core.utils.exceptions.JadxRuntimeException;
import jadx.core.utils.files.FileUtils;
import jadx.plugins.input.java.JavaClassReader;
import jadx.plugins.input.java.JavaInputLoader;
import jadx.zip.IZipEntry;
import jadx.zip.ZipContent;
import jadx.zip.ZipReader;

/**
 * Search code which java can load with plugin, but jadx doesn't show
 */
final class HiddenClassSearch {
	private static final Logger LOG = LoggerFactory.getLogger(HiddenClassSearch.class);

	private static final byte[] ZIP_END_SIGN = { 'P', 'K', 5, 6 };
	private static final long MAX_CLASSES_SIZE = 512 * 1024 * 1024;
	private static final int MAX_TEXT_SIZE = 1024 * 1024;
	private static final int ACC_MODULE = 0x8000;
	private static final int JAVA_9_CLASS_VERSION = 53;

	private static final Pattern LINE_CONTINUE = Pattern.compile("(?:\\r\\n|\\r|\\n) ");
	private static final Pattern CLASS_PATH_ATTR =
			Pattern.compile("^Class-Path:([^\\r\\n]*)", Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
	/**
	 * Absolute path, parent directory or encoded symbols
	 */
	private static final Pattern OUTSIDE_REFERENCE = Pattern.compile("^[/\\\\]|\\.\\.|[:%]");

	private final RootNode root;
	private final ZipReader zipReader;
	private final Path tempDir;
	private final MessageDigest digest;

	private final Map<ByteBuffer, String> loadedClasses = new HashMap<>();
	private final Set<String> hidden = new TreeSet<>();
	private long classesSize;

	static List<String> search(RootNode root, ZipReader zipReader, File pluginFile) {
		try {
			return new HiddenClassSearch(root, zipReader).process(pluginFile);
		} catch (Exception e) {
			LOG.error("Hidden classes search failed for file: {}", pluginFile, e);
			return Collections.singletonList("Unknown, check failed: " + e.getMessage());
		}
	}

	private HiddenClassSearch(RootNode root, ZipReader zipReader) throws IOException {
		this.root = root;
		this.zipReader = zipReader;
		this.tempDir = Files.createDirectories(root.getArgs().getFilesGetter().getTempDir());
		try {
			this.digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new JadxRuntimeException("Digest not found", e);
		}
	}

	private List<String> process(File pluginFile) throws IOException {
		collectLoadedClasses(pluginFile);
		if (pluginFile.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
			checkZip(pluginFile);
		} else {
			checkJar(pluginFile, pluginFile.getName());
		}
		return new ArrayList<>(hidden);
	}

	private void collectLoadedClasses(File pluginFile) {
		Map<String, Set<ByteBuffer>> versions = new HashMap<>();
		JavaInputLoader loader = new JavaInputLoader(zipReader, tempDir);
		for (JavaClassReader reader : loader.collectFiles(Collections.singletonList(pluginFile.toPath()))) {
			try {
				String clsName = ArgType.parse(reader.loadClassData().getType()).getObject();
				ByteBuffer hash = hash(reader.getData());
				loadedClasses.put(hash, clsName);
				versions.computeIfAbsent(clsName, k -> new HashSet<>()).add(hash);
			} catch (Exception e) {
				LOG.warn("Failed to parse class: {}", reader, e);
			}
		}
		versions.forEach((clsName, hashes) -> {
			if (hashes.size() > 1) {
				hidden.add(clsName + " (found " + hashes.size() + " different classes with this name, only one is shown)");
			}
		});
	}

	private void checkZip(File zipFile) throws IOException {
		try (ZipContent zip = zipReader.open(zipFile)) {
			for (IZipEntry entry : zip.getEntries()) {
				if (entry.isDirectory()) {
					continue;
				}
				// file name can be changed by file system on unpack
				if (entry.getName().toLowerCase(Locale.ROOT).contains(".class")) {
					try (InputStream in = entry.getInputStream()) {
						checkClass(in, entry.getName());
					}
				}
				if (isZip(entry)) {
					checkZipEntry(entry);
				}
			}
		}
	}

	private static boolean isZip(IZipEntry entry) throws IOException {
		try (InputStream in = entry.getInputStream()) {
			return PluginApiScan.contains(in, ZIP_END_SIGN);
		}
	}

	private void checkZipEntry(IZipEntry entry) throws IOException {
		Path file = Files.createTempFile(tempDir, FileUtils.JADX_TMP_PREFIX, ".jar");
		try {
			try (InputStream in = entry.getInputStream()) {
				Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
			}
			checkJar(file.toFile(), entry.getName());
		} finally {
			Files.deleteIfExists(file);
		}
	}

	// plugin loader uses java classes to read jar, results of jadx zip reader can be different
	private void checkJar(File jarFile, String jarName) throws IOException {
		try (ZipFile jar = openJar(jarFile, jarName)) {
			if (jar == null) {
				return;
			}
			for (ZipEntry entry : Collections.list(jar.entries())) {
				String name = entry.getName();
				try {
					if (name.equalsIgnoreCase("META-INF/MANIFEST.MF") || name.equalsIgnoreCase("META-INF/INDEX.LIST")) {
						checkReferences(jar, entry, jarName);
					} else if (name.endsWith(".class")) {
						try (InputStream in = jar.getInputStream(entry)) {
							checkClass(in, jarName + ": " + name);
						}
					}
				} catch (Exception e) {
					LOG.warn("Failed to check file: {} from jar: {}", name, jarName, e);
					hidden.add(jarName + ": " + name);
				}
			}
		}
	}

	private static @Nullable ZipFile openJar(File jarFile, String jarName) throws IOException {
		try {
			return new ZipFile(jarFile);
		} catch (ZipException e) {
			LOG.debug("Not a jar: {}", jarName, e);
			return null;
		}
	}

	/**
	 * Class path in manifest and jar index can add other files, only files from the same zip are
	 * checked here
	 */
	private void checkReferences(ZipFile jar, ZipEntry entry, String jarName) throws IOException {
		String content;
		try (InputStream in = jar.getInputStream(entry)) {
			byte[] bytes = in.readNBytes(MAX_TEXT_SIZE);
			if (bytes.length == MAX_TEXT_SIZE) {
				hidden.add(jarName + ": " + entry.getName() + " is too big to check");
			}
			content = new String(bytes, StandardCharsets.UTF_8);
		}
		String references = content;
		if (entry.getName().toUpperCase(Locale.ROOT).endsWith(".MF")) {
			Matcher matcher = CLASS_PATH_ATTR.matcher(LINE_CONTINUE.matcher(content).replaceAll(""));
			StringBuilder sb = new StringBuilder();
			while (matcher.find()) {
				sb.append(matcher.group(1)).append(' ');
			}
			references = sb.toString();
		}
		for (String reference : references.split("\\s+")) {
			if (OUTSIDE_REFERENCE.matcher(reference).find() && !reference.equals("JarIndex-Version:")) {
				hidden.add(jarName + ": code from " + reference);
			}
		}
	}

	private void checkClass(InputStream in, String source) {
		try {
			byte[] bytes = in.readNBytes((int) (MAX_CLASSES_SIZE - classesSize));
			classesSize += bytes.length;
			String clsName = loadedClasses.get(hash(bytes));
			if (clsName != null && root.resolveRawClass(clsName) != null) {
				return;
			}
			if (isModuleInfo(bytes, source)) {
				return;
			}
		} catch (Exception e) {
			LOG.warn("Failed to read class: {}", source, e);
		}
		hidden.add(source);
	}

	/**
	 * Module info doesn't contain code, java refuse to load it as a class.
	 * But module flag is ignored in classes for older java versions.
	 */
	private static boolean isModuleInfo(byte[] bytes, String source) {
		return source.endsWith("module-info.class")
				&& bytes.length > 8 && ByteBuffer.wrap(bytes).getShort(6) >= JAVA_9_CLASS_VERSION
				&& (new JavaClassReader(0, source, bytes).loadClassData().getAccessFlags() & ACC_MODULE) != 0;
	}

	private ByteBuffer hash(byte[] bytes) {
		return ByteBuffer.wrap(digest.digest(bytes));
	}
}
