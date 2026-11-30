package com.gentics.mesh.portal.content;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import io.vertx.core.Vertx;
import io.vertx.ext.web.common.WebEnvironment;
import io.vertx.ext.web.templ.handlebars.HandlebarsTemplateEngine;

/**
 * Test rendering of templates located in different directories of the template path, when the
 * template cache of the engine is enabled.
 *
 * <p>
 * Partials are resolved relative to the directory of the rendered (top level) template. The
 * template structure used is:
 * </p>
 *
 * <pre>
 * templates/
 *   root.hbs                 ROOT[{{> partials/p }}]
 *   partials/p.hbs           root-partial
 *   sub/
 *     sub.hbs                SUB[{{> partials/p }}]
 *     partials/p.hbs         sub-partial
 *   other/
 *     plain.hbs              PLAIN
 * </pre>
 */
public abstract class AbstractTemplateEngineSubdirectoryTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private String previousEnvironment;

	private Vertx vertx;

	private HandlebarsTemplateEngine engine;

	private File templates;

	@Before
	public void setup() throws IOException {
		// The template cache is only enabled when vert.x web is NOT in development mode.
		previousEnvironment = System.getProperty(WebEnvironment.SYSTEM_PROPERTY_NAME);
		System.setProperty(WebEnvironment.SYSTEM_PROPERTY_NAME, "prod");

		templates = tmp.newFolder("templates");
		write("root.hbs", "ROOT[{{> partials/p }}]");
		write("partials/p.hbs", "root-partial");
		write("sub/sub.hbs", "SUB[{{> partials/p }}]");
		write("sub/partials/p.hbs", "sub-partial");
		write("other/plain.hbs", "PLAIN");

		// A fresh Vert.x instance per test, because the template cache is a Vert.x wide local map.
		vertx = Vertx.vertx();
		engine = createEngine(vertx);
	}

	@After
	public void tearDown() throws Exception {
		if (previousEnvironment == null) {
			System.clearProperty(WebEnvironment.SYSTEM_PROPERTY_NAME);
		} else {
			System.setProperty(WebEnvironment.SYSTEM_PROPERTY_NAME, previousEnvironment);
		}

		vertx.close().await(10, TimeUnit.SECONDS);
	}

	/**
	 * Create the engine under test.
	 */
	protected abstract HandlebarsTemplateEngine createEngine(Vertx vertx);

	/**
	 * Sanity check: every template renders correctly when it is the first one to be rendered.
	 */
	@Test
	public void testRenderSingleTemplates() throws Exception {
		assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");
		engine.clearCache();
		assertThat(render("sub/sub.hbs")).isEqualTo("SUB[sub-partial]");
		engine.clearCache();
		assertThat(render("other/plain.hbs")).isEqualTo("PLAIN");
	}

	/**
	 * A cached template in the root directory must still use its own partials, after a template in
	 * a subdirectory (which has a partial with the same name) has been compiled.
	 */
	@Test
	public void testCachedRootTemplateAfterSubdirTemplate() throws Exception {
		assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");
		assertThat(render("sub/sub.hbs")).isEqualTo("SUB[sub-partial]");

		// root.hbs comes from the cache now
		assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");
	}

	/**
	 * A cached template in a subdirectory must still use its own partials, after a template in
	 * the root directory has been compiled.
	 */
	@Test
	public void testCachedSubdirTemplateAfterRootTemplate() throws Exception {
		assertThat(render("sub/sub.hbs")).isEqualTo("SUB[sub-partial]");
		assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");

		// sub/sub.hbs comes from the cache now
		assertThat(render("sub/sub.hbs")).isEqualTo("SUB[sub-partial]");
	}

	/**
	 * A cached template must still find its partials after a template from another directory,
	 * which does not contain the partial, has been compiled.
	 */
	@Test
	public void testCachedRootTemplateAfterTemplateInOtherDirectory() throws Exception {
		assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");
		assertThat(render("other/plain.hbs")).isEqualTo("PLAIN");

		// root.hbs comes from the cache now, but other/partials/p.hbs does not exist
		assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");
	}

	/**
	 * Render templates from different directories concurrently.
	 */
	@Test
	public void testConcurrentRendering() throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(8);
		try {
			List<Callable<Void>> tasks = new ArrayList<>();
			for (int i = 0; i < 500; i++) {
				tasks.add(() -> {
					assertThat(render("root.hbs")).isEqualTo("ROOT[root-partial]");
					return null;
				});
				tasks.add(() -> {
					assertThat(render("sub/sub.hbs")).isEqualTo("SUB[sub-partial]");
					return null;
				});
				tasks.add(() -> {
					assertThat(render("other/plain.hbs")).isEqualTo("PLAIN");
					return null;
				});
			}
			for (Future<Void> result : executor.invokeAll(tasks)) {
				result.get();
			}
		} finally {
			executor.shutdownNow();
		}
	}

	private void write(String path, String content) throws IOException {
		File file = new File(templates, path);
		file.getParentFile().mkdirs();
		Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
	}

	private String render(String template) throws Exception {
		// Same path construction as in the TemplateHandler
		String path = new File(templates, template).getAbsolutePath();
		return engine.render(new HashMap<>(), path).await(10, TimeUnit.SECONDS).toString();
	}
}
