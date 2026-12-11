package com.gentics.mesh.portal.i18n;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.ResourceBundle.Control;

import javax.inject.Inject;
import javax.inject.Singleton;

import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.config.option.CachingOptions;
import com.gentics.mesh.portal.implementation.ImplementationPaths;

/**
 * Control for {@link ResourceBundle} implementation that reads translations from YAML files located in configured i18n path (see {@link PortalConfig#getI18nPath()}).
 *
 * <p>
 *     The translations of the portal implementation of a CMS branch are read from its own i18n folder. The base name
 *     of such a bundle contains the folder (see {@link #baseName(String, ImplementationPaths)}), because the
 *     {@link ResourceBundle} cache does not distinguish bundles by their control.
 * </p>
 */
@Singleton
public class YamlResourceBundleControl extends Control {
	/**
	 * Supported formats (i.e. extensions)
	 */
	private final static List<String> FORMATS = Arrays.asList("yml", "yaml");

	/**
	 * Separator between the bundle name and the i18n folder in a base name.
	 */
	private final static char FOLDER_SEPARATOR = '#';

	/**
	 * Get the base name for loading the given bundle from the i18n folder of the given portal implementation.
	 *
	 * @param bundle bundle name
	 * @param paths folders of the portal implementation of a CMS branch, null for the configured i18n path
	 * @return base name
	 */
	public static String baseName(String bundle, ImplementationPaths paths) {
		if (paths == null) {
			return bundle;
		}

		return bundle + FOLDER_SEPARATOR + paths.i18n().toAbsolutePath();
	}

	private final PortalConfig config;

	@Inject
	public YamlResourceBundleControl(PortalConfig config) {
		this.config = config;
	}

	@Override
	public List<String> getFormats(String baseName) {
		return FORMATS;
	}

	@Override
	public ResourceBundle newBundle(String baseName, Locale locale, String format, ClassLoader loader, boolean reload)
			throws IllegalAccessException, InstantiationException, IOException {
		Objects.requireNonNull(baseName, "Basename must not be null");
		Objects.requireNonNull(locale, "Locale must not be null");
		Objects.requireNonNull(format, "Format must not be null");
		Objects.requireNonNull(loader, "Classloader must not be null");

		ResourceBundle bundle = null;
		File file = getFile(baseName, locale, format);
		if (file != null && file.exists()) {
			try (InputStream in = new FileInputStream(file)) {
				bundle = new YamlResourceBundle(in);
			}
		}

		return bundle;
	}

	@Override
	public long getTimeToLive(String baseName, Locale locale) {
		Objects.requireNonNull(baseName, "Basename must not be null");
		Objects.requireNonNull(locale, "Locale must not be null");

		CachingOptions options = config.getCachingOptions();

		if (options == null) {
			options = new CachingOptions();
		}

		if (!options.isEnabled()) {
			return TTL_DONT_CACHE;
		}

		return super.getTimeToLive(baseName, locale);
	}

	@Override
	public boolean needsReload(String baseName, Locale locale, String format, ClassLoader loader, ResourceBundle bundle, long loadTime) {
		Objects.requireNonNull(baseName, "Basename must not be null");
		Objects.requireNonNull(locale, "Locale must not be null");
		Objects.requireNonNull(format, "Format must not be null");
		Objects.requireNonNull(loader, "Classloader must not be null");

		File file = getFile(baseName, locale, format);

		if (file != null && file.exists()) {
			return file.lastModified() > loadTime;
		} else {
			return false;
		}
	}

	/**
	 * Get the resource file (may be null)
	 * @param baseName base name
	 * @param locale locale
	 * @param format format
	 * @return file (or null)
	 */
	protected File getFile(String baseName, Locale locale, String format) {
		if (FORMATS.contains(format)) {
			String folder = config.getI18nPath();
			int separator = baseName.indexOf(FOLDER_SEPARATOR);

			if (separator >= 0) {
				folder = baseName.substring(separator + 1);
				baseName = baseName.substring(0, separator);
			}

			String bundleName = toBundleName(baseName, locale);
			String resourceName = toResourceName(bundleName, format);

			return new File(folder, resourceName);
		} else {
			return null;
		}
	}
}
