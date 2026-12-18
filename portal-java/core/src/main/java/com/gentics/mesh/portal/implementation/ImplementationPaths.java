package com.gentics.mesh.portal.implementation;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

import com.gentics.mesh.portal.config.PortalConfig;

/**
 * Folders of a portal implementation, into which the folders of its package are extracted.
 *
 * @param templates folder of the handlebars templates
 * @param queries folder of the GraphQL queries
 * @param i18n folder of the YAML resource bundles
 * @param staticFiles folder of the static files
 */
public record ImplementationPaths(Path templates, Path queries, Path i18n, Path staticFiles) {

	/**
	 * Get the configured folders (used for the portal implementation of the default branch, and when no portal
	 * implementation is configured).
	 *
	 * @param config portal configuration
	 * @return configured folders
	 */
	public static ImplementationPaths of(PortalConfig config) {
		return new ImplementationPaths(Paths.get(config.getTemplatesPath()), Paths.get(config.getQueryPath()),
			Paths.get(config.getI18nPath()), Paths.get(config.getStaticHandlerOptions().getImplementationPath()));
	}

	/**
	 * Get the folders below the given root folder, named like the folders of the package.
	 *
	 * @param root root folder
	 * @return folders below the root folder
	 */
	public static ImplementationPaths under(Path root) {
		return new ImplementationPaths(root.resolve(PortalImplementationService.FOLDER_TEMPLATES),
			root.resolve(PortalImplementationService.FOLDER_QUERIES), root.resolve(PortalImplementationService.FOLDER_I18N),
			root.resolve(PortalImplementationService.FOLDER_STATIC));
	}

	/**
	 * Get the target folders for the {@link PortalImplementationExtractor}.
	 *
	 * @return map of package folder names to the folders
	 */
	public Map<String, Path> targets() {
		Map<String, Path> targets = new LinkedHashMap<>();

		targets.put(PortalImplementationService.FOLDER_TEMPLATES, templates);
		targets.put(PortalImplementationService.FOLDER_QUERIES, queries);
		targets.put(PortalImplementationService.FOLDER_I18N, i18n);
		targets.put(PortalImplementationService.FOLDER_STATIC, staticFiles);

		return targets;
	}
}
