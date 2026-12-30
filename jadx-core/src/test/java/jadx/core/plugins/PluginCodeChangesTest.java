package jadx.core.plugins;

import java.io.File;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import jadx.api.JadxDecompiler;
import jadx.api.ResourceFile;
import jadx.api.ResourcesLoader;
import jadx.api.plugins.CustomResourcesLoader;
import jadx.api.plugins.JadxPlugin;
import jadx.api.plugins.JadxPluginContext;
import jadx.api.plugins.JadxPluginInfo;
import jadx.api.plugins.JadxPluginInfoBuilder;
import jadx.api.plugins.events.JadxEvents;
import jadx.api.plugins.events.types.ReloadProject;
import jadx.api.plugins.input.data.impl.EmptyCodeLoader;
import jadx.api.plugins.pass.JadxPassInfo;
import jadx.api.plugins.pass.impl.SimpleJadxPassInfo;
import jadx.api.plugins.pass.types.JadxPreparePass;
import jadx.core.dex.nodes.RootNode;

import static org.assertj.core.api.Assertions.assertThat;

public class PluginCodeChangesTest {

	@Test
	public void pluginWithoutCodeChangesNotUsedInHash() {
		TestPlugin guiPlugin = new TestPlugin("gui-plugin", context -> context.events().addListener(JadxEvents.RELOAD_PROJECT, ev -> {
		}));
		try (JadxDecompiler decompiler = new JadxDecompiler()) {
			assertThat(initPlugin(decompiler, guiPlugin).canChangeCode()).isFalse();
			assertThat(codeHash(decompiler)).isEqualTo(codeHash());
		}
	}

	static Stream<Consumer<JadxPluginContext>> codeChanges() {
		return Stream.of(
				context -> context.addPass(new TestPass()),
				context -> context.addCodeInput(files -> EmptyCodeLoader.INSTANCE),
				context -> context.registerInputsHashSupplier(() -> "hash"),
				context -> context.getResourcesLoader().addResContainerFactory((resFile, content) -> null),
				// changes without plugin context
				context -> context.getDecompiler().addCustomPass(new TestPass()),
				context -> context.getDecompiler().addCustomCodeLoader(EmptyCodeLoader.INSTANCE),
				context -> context.getDecompiler().addCustomResourcesLoader(new TestResourcesLoader()),
				context -> context.getArgs().setReplaceConsts(false));
	}

	@ParameterizedTest
	@MethodSource("codeChanges")
	public void codeChangesDetected(Consumer<JadxPluginContext> init) {
		try (JadxDecompiler decompiler = new JadxDecompiler()) {
			assertThat(initPlugin(decompiler, new TestPlugin("code-plugin", init)).canChangeCode()).isTrue();
			assertThat(codeHash(decompiler)).isNotEqualTo(codeHash());
		}
	}

	@Test
	public void otherPluginsNotMarked() {
		try (JadxDecompiler decompiler = new JadxDecompiler()) {
			JadxPluginManager pluginManager = decompiler.getPluginManager();
			PluginRuntime first = pluginManager.register(new TestPlugin("a", context -> context.addPass(new TestPass())));
			PluginRuntime second = pluginManager.register(new TestPlugin("b", context -> {
			}));
			pluginManager.initResolved(decompiler);
			assertThat(first.canChangeCode()).isTrue();
			assertThat(second.canChangeCode()).isFalse();
		}
	}

	@Test
	public void failedPluginUsedInHash() {
		TestPlugin plugin = new TestPlugin("code-plugin", context -> {
			context.addPass(new TestPass());
			throw new IllegalStateException("test");
		});
		try (JadxDecompiler decompiler = new JadxDecompiler()) {
			PluginRuntime runtime = initPlugin(decompiler, plugin);
			assertThat(runtime.isInitialized()).isFalse();
			assertThat(runtime.canChangeCode()).isTrue();
			assertThat(codeHash(decompiler)).isNotEqualTo(codeHash());
		}
	}

	@Test
	public void replacedPluginChangesHash() {
		TestPlugin first = new TestPlugin("first", context -> context.addPass(new TestPass()));
		TestPlugin second = new TestPlugin("second", context -> context.addPass(new TestPass()));
		assertThat(codeHash(first)).isNotEqualTo(codeHash(second));
	}

	@Test
	public void unloadRemovesOnlyOwnListeners() throws InterruptedException {
		AtomicInteger removedCalls = new AtomicInteger();
		CountDownLatch keptCalled = new CountDownLatch(1);
		try (JadxDecompiler decompiler = new JadxDecompiler()) {
			JadxPluginManager pluginManager = decompiler.getPluginManager();
			PluginRuntime removed = pluginManager.register(new TestPlugin("a-removed",
					context -> context.events().addListener(JadxEvents.RELOAD_PROJECT, ev -> removedCalls.incrementAndGet())));
			pluginManager.register(new TestPlugin("b-kept",
					context -> context.events().addListener(JadxEvents.RELOAD_PROJECT, ev -> keptCalled.countDown())));
			pluginManager.initResolved(decompiler);

			removed.unload();
			decompiler.events().send(ReloadProject.EVENT);

			// listeners are called one by one in order of registration
			assertThat(keptCalled.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(removedCalls).hasValue(0);
		}
	}

	private static PluginRuntime initPlugin(JadxDecompiler decompiler, JadxPlugin plugin) {
		PluginRuntime runtime = decompiler.getPluginManager().register(plugin);
		assertThat(runtime).isNotNull();
		decompiler.getPluginManager().initResolved(decompiler);
		return runtime;
	}

	private static String codeHash(JadxPlugin... plugins) {
		try (JadxDecompiler decompiler = new JadxDecompiler()) {
			for (JadxPlugin plugin : plugins) {
				initPlugin(decompiler, plugin);
			}
			return codeHash(decompiler);
		}
	}

	private static String codeHash(JadxDecompiler decompiler) {
		return decompiler.getArgs().makeCodeArgsHash(decompiler);
	}

	private static final class TestPlugin implements JadxPlugin {
		private final String pluginId;
		private final Consumer<JadxPluginContext> init;

		private TestPlugin(String pluginId, Consumer<JadxPluginContext> init) {
			this.pluginId = pluginId;
			this.init = init;
		}

		@Override
		public JadxPluginInfo getPluginInfo() {
			return JadxPluginInfoBuilder.pluginId(pluginId).name(pluginId).description("test").build();
		}

		@Override
		public void init(JadxPluginContext context) {
			init.accept(context);
		}
	}

	private static final class TestPass implements JadxPreparePass {
		@Override
		public JadxPassInfo getInfo() {
			return new SimpleJadxPassInfo("TestPass");
		}

		@Override
		public void init(RootNode root) {
		}
	}

	private static final class TestResourcesLoader implements CustomResourcesLoader {
		@Override
		public boolean load(ResourcesLoader loader, List<ResourceFile> list, File file) {
			return false;
		}

		@Override
		public void close() {
		}
	}
}
