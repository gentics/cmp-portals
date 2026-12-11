package com.gentics.mesh.portal.i18n;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.ResourceBundle;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.implementation.ImplementationPaths;

/**
 * Test cases for loading the bundles of the portal implementation of a CMS branch with the {@link YamlResourceBundleControl}.
 */
public class YamlResourceBundleControlTest {

	private Path dir;
	private YamlResourceBundleControl control;
	private ImplementationPaths branch1;
	private ImplementationPaths branch2;

	@Before
	public void setup() throws Exception {
		ResourceBundle.clearCache();
		dir = Files.createTempDirectory("yaml-bundles");

		Path defaultI18n = Files.createDirectories(dir.resolve("i18n"));
		Files.writeString(defaultI18n.resolve("portal_de.yml"), "greeting: default");

		branch1 = ImplementationPaths.under(dir.resolve("branch1"));
		Files.createDirectories(branch1.i18n());
		Files.writeString(branch1.i18n().resolve("portal_de.yml"), "greeting: branch 1");

		branch2 = ImplementationPaths.under(dir.resolve("branch2"));
		Files.createDirectories(branch2.i18n());
		Files.writeString(branch2.i18n().resolve("portal_de.yml"), "greeting: branch 2");

		control = new YamlResourceBundleControl(new PortalConfig().setI18nPath(defaultI18n.toString()));
	}

	@After
	public void cleanup() {
		ResourceBundle.clearCache();
		FileUtils.deleteQuietly(dir.toFile());
	}

	/**
	 * Test that the same bundle is loaded from the configured i18n path and from the i18n folders of the portal
	 * implementations of CMS branches, also when the bundles are cached.
	 */
	@Test
	public void testBranchFolders() {
		Locale de = new Locale("de");

		// Load twice, so that the second lookup uses the cache
		for (int i = 0; i < 2; i++) {
			assertThat(get(null, de)).as("Default translation").isEqualTo("default");
			assertThat(get(branch1, de)).as("Translation of branch 1").isEqualTo("branch 1");
			assertThat(get(branch2, de)).as("Translation of branch 2").isEqualTo("branch 2");
		}
	}

	private String get(ImplementationPaths paths, Locale locale) {
		return ResourceBundle.getBundle(YamlResourceBundleControl.baseName("portal", paths), locale, control).getString("greeting");
	}
}
