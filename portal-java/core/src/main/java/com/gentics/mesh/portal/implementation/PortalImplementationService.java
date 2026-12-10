package com.gentics.mesh.portal.implementation;

import static com.gentics.mesh.core.rest.MeshEvent.NODE_DELETED;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_MOVED;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_PUBLISHED;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_UNPUBLISHED;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.core.rest.graphql.GraphQLError;
import com.gentics.mesh.core.rest.graphql.GraphQLRequest;
import com.gentics.mesh.core.rest.graphql.GraphQLResponse;
import com.gentics.mesh.parameter.client.VersioningParametersImpl;
import com.gentics.mesh.portal.api.PortalEvents;
import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.queries.QueryStoreImpl;
import com.gentics.mesh.rest.client.EventbusEvent;
import com.gentics.mesh.rest.client.MeshBinaryResponse;
import com.gentics.mesh.rest.client.MeshRestClient;
import com.gentics.mesh.rest.client.MeshRestClientUtil;
import com.gentics.mesh.rest.client.MeshWebsocket;

import io.reactivex.Completable;
import io.reactivex.Observable;
import io.reactivex.schedulers.Schedulers;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Loads the files of the {@link PortalConfig#getPortalImplementation() configured portal implementation} from Mesh.
 *
 * <p>
 *     The portal implementation is a published node of the schema {@link PortalConfig#getImplementationSchema()},
 *     which is a direct child of the root node of the configured Mesh project (default branch), and has the configured
 *     keyword in its field {@value #FIELD_KEYWORD} and an empty field {@value #FIELD_BRANCH}. Its binary field
 *     {@value #FIELD_PACKAGE} contains a zip file, which is extracted by the {@link PortalImplementationExtractor}.
 * </p>
 *
 * <p>
 *     After the initial synchronization on startup, Mesh events for nodes of the implementation schema (and
 *     reconnections to the Mesh eventbus) trigger another synchronization. The package is only extracted again, when
 *     its checksum changed. After an update, the query caches are invalidated and
 *     {@link PortalEvents#PORTAL_IMPLEMENTATION_UPDATED} is published.
 * </p>
 *
 * <p>
 *     The CMS publishes the portal implementation of a CMS branch as an additional node with the same keyword, which has
 *     the global ID of the CMS branch in its field {@value #FIELD_BRANCH}. It is loaded by
 *     {@link #syncBranch(String, boolean)} into a separate folder per CMS branch below
 *     {@link PortalConfig#getBranchImplementationsPath()}. Each synchronization of the default portal implementation
 *     deletes the folders of CMS branches, which have no portal implementation in Mesh anymore.
 * </p>
 */
@Singleton
public class PortalImplementationService {

	private static final Logger log = LoggerFactory.getLogger(PortalImplementationService.class);

	public static final String FIELD_KEYWORD = "keyword";
	public static final String FIELD_PACKAGE = "package";
	public static final String FIELD_BRANCH = "branch";

	/** Allowed global IDs of CMS branches (they are used as folder names). */
	public static final Pattern CMS_BRANCH_PATTERN = Pattern.compile("[0-9A-Za-z][0-9A-Za-z.-]*");

	public static final String FOLDER_TEMPLATES = "templates";
	public static final String FOLDER_QUERIES = "queries";
	public static final String FOLDER_I18N = "i18n";
	public static final String FOLDER_STATIC = "static";

	/** Placeholder for the implementation schema name in {@link #IMPLEMENTATION_QUERY}. */
	private static final String SCHEMA_PLACEHOLDER = "%implementationSchema%";

	/**
	 * GraphQL query loading the children of the root node with the implementation schema and the given keyword (the
	 * portal implementation and its versions in CMS branches).
	 */
	static final String IMPLEMENTATION_QUERY = String.join("\n",
		"query ($keyword: String) {",
		"  rootNode {",
		"    children(filter: {schema: {is: %implementationSchema%}, fields: {%implementationSchema%: {keyword: {equals: $keyword}}}}) {",
		"      elements {",
		"        uuid",
		"        language",
		"        fields { ... on %implementationSchema% { branch package { binaryUuid fileName sha512sum } } }",
		"      }",
		"    }",
		"  }",
		"}");

	private static final MeshEvent[] EVENTS = { NODE_PUBLISHED, NODE_UNPUBLISHED, NODE_MOVED, NODE_DELETED };

	private final PortalConfig config;
	private final MeshRestClient meshClient;
	private final MeshWebsocket eventbus;
	private final Vertx vertx;
	private final PortalImplementationExtractor extractor = new PortalImplementationExtractor();

	/** Checksum of the last extracted package. */
	private String appliedChecksum;

	/** Global IDs of the CMS branches, which were synchronized by {@link #syncBranch(String, boolean)}. */
	private final Set<String> syncedBranches = new HashSet<>();

	/** Checksums of the packages extracted for CMS branches (by global ID). Contains only branches with an extracted package. */
	private final Map<String, String> branchChecksums = new HashMap<>();

	private boolean started = false;

	@Inject
	public PortalImplementationService(PortalConfig config, MeshRestClient meshClient, MeshWebsocket eventbus, Vertx vertx) {
		this.config = config;
		this.meshClient = meshClient;
		this.eventbus = eventbus;
		this.vertx = vertx;
	}

	/**
	 * Check whether a portal implementation is configured.
	 *
	 * @return {@code true} when a portal implementation keyword is configured
	 */
	public boolean isEnabled() {
		return StringUtils.isNotBlank(config.getPortalImplementation());
	}

	/**
	 * Synchronize the portal implementation (blocking) and start listening to changes in Mesh. Does nothing when no
	 * portal implementation is configured, or when it was already started.
	 */
	public synchronized void start() {
		if (!isEnabled() || started) {
			return;
		}

		started = true;

		log.info("Loading portal implementation {} from Mesh project {}", config.getPortalImplementation(), config.getMeshProject());

		try {
			synchronize().blockingAwait();
		} catch (Exception e) {
			log.error("Could not load portal implementation {}, using local files: {}", config.getPortalImplementation(), e.getMessage(), e);
		}

		eventbus.registerEvents(EVENTS);
		Observable.merge(
			eventbus.connections(),
			eventbus.events()
				.filter(MeshRestClientUtil.isOneOf(EVENTS))
				.filter(this::isImplementationEvent)
		).concatMapCompletable(ignore -> synchronize()
			.subscribeOn(Schedulers.io())
			.doOnError(e -> log.error("Could not update portal implementation {}: {}", config.getPortalImplementation(), e.getMessage(), e))
			.onErrorComplete()
		).subscribe();
	}

	/**
	 * Load the portal implementation from Mesh and extract its package, if it changed since the last synchronization.
	 *
	 * @return completable
	 */
	public Completable synchronize() {
		return Completable.fromAction(this::doSynchronize);
	}

	/**
	 * Check whether the event concerns a node of the implementation schema in the configured project.
	 */
	private boolean isImplementationEvent(EventbusEvent event) {
		JsonNode body = event.getBodyAsJson();

		if (body == null) {
			return false;
		}

		return config.getMeshProject().equals(body.path("project").path("name").asText())
			&& config.getImplementationSchema().equals(body.path("schema").path("name").asText());
	}

	private synchronized void doSynchronize() throws IOException {
		String keyword = config.getPortalImplementation();
		JsonArray implementations = findImplementations();

		cleanupBranches(implementations);

		Loaded loaded = load(select(implementations, null), null, getTargets(), appliedChecksum);

		if (loaded == null || !loaded.updated()) {
			return;
		}

		appliedChecksum = loaded.checksum();
		QueryStoreImpl.invalidateAllCaches();
		vertx.eventBus().publish(PortalEvents.PORTAL_IMPLEMENTATION_UPDATED.address(), keyword);

		log.info("Portal implementation {} was updated", keyword);
	}

	/**
	 * Load the portal implementation of the given CMS branch (blocking) and extract its package into a folder for this
	 * CMS branch, if it changed since the last synchronization of the CMS branch.
	 *
	 * <p>
	 *     When the package was updated, the query caches and resource bundle caches are invalidated, and
	 *     {@link PortalEvents#PORTAL_IMPLEMENTATION_UPDATED} is published.
	 * </p>
	 *
	 * @param cmsBranch global ID of the CMS branch
	 * @param force {@code true} to always check for changes, {@code false} to only check, when the CMS branch was not
	 * 		synchronized before
	 * @return the folders of the implementation of the CMS branch, or empty, when no portal implementation is
	 * 		configured, the global ID is invalid, or there is no portal implementation for the CMS branch
	 */
	public synchronized Optional<ImplementationPaths> syncBranch(String cmsBranch, boolean force) {
		if (!isEnabled() || !isValidCmsBranch(cmsBranch)) {
			return Optional.empty();
		}

		ImplementationPaths paths = getBranchPaths(cmsBranch);

		if (force || !syncedBranches.contains(cmsBranch)) {
			try {
				Loaded loaded = load(select(findImplementations(), cmsBranch), cmsBranch, paths.targets(), branchChecksums.get(cmsBranch));

				syncedBranches.add(cmsBranch);

				if (loaded == null) {
					branchChecksums.remove(cmsBranch);
				} else if (loaded.updated()) {
					branchChecksums.put(cmsBranch, loaded.checksum());
					QueryStoreImpl.invalidateAllCaches();
					ResourceBundle.clearCache();
					vertx.eventBus().publish(PortalEvents.PORTAL_IMPLEMENTATION_UPDATED.address(), config.getPortalImplementation());

					log.info("Portal implementation {} of CMS branch {} was updated", config.getPortalImplementation(), cmsBranch);
				}
			} catch (Exception e) {
				log.error("Could not load portal implementation {} of CMS branch {}: {}", config.getPortalImplementation(), cmsBranch,
					e.getMessage(), e);
			}
		}

		return branchChecksums.containsKey(cmsBranch) ? Optional.of(paths) : Optional.empty();
	}

	/**
	 * Check whether the given string is a valid global ID of a CMS branch (see {@link #CMS_BRANCH_PATTERN}).
	 *
	 * @param cmsBranch checked string (may be null)
	 * @return true when valid
	 */
	public static boolean isValidCmsBranch(String cmsBranch) {
		return cmsBranch != null && CMS_BRANCH_PATTERN.matcher(cmsBranch).matches();
	}

	/**
	 * Get the folders of the portal implementation of the CMS branch with given global ID.
	 *
	 * @param cmsBranch global ID of the CMS branch
	 * @return folders below {@link PortalConfig#getBranchImplementationsPath()}
	 */
	ImplementationPaths getBranchPaths(String cmsBranch) {
		return ImplementationPaths.under(Paths.get(config.getBranchImplementationsPath()).resolve(cmsBranch));
	}

	/**
	 * Delete the folders of CMS branches below {@link PortalConfig#getBranchImplementationsPath()}, which have no
	 * portal implementation in the given list, and forget their state (and the state of CMS branches without extracted
	 * package, so that they are loaded again by the next request). Only folders, which have a valid global ID as name
	 * (see {@link #CMS_BRANCH_PATTERN}), are deleted.
	 *
	 * @param implementations portal implementations as returned by {@link #findImplementations()}
	 * @throws IOException when a folder could not be deleted
	 */
	private void cleanupBranches(JsonArray implementations) throws IOException {
		Set<String> existing = new HashSet<>();

		for (int i = 0; i < implementations.size(); i++) {
			String cmsBranch = branchOf(implementations.getJsonObject(i));

			if (!cmsBranch.isEmpty()) {
				existing.add(cmsBranch);
			}
		}

		// CMS branches without extracted package (e.g. not found before) are checked again with the next request
		branchChecksums.keySet().retainAll(existing);
		syncedBranches.retainAll(branchChecksums.keySet());

		Path root = Paths.get(config.getBranchImplementationsPath());

		if (!Files.isDirectory(root)) {
			return;
		}

		List<Path> obsolete;

		try (Stream<Path> folders = Files.list(root)) {
			obsolete = folders.filter(Files::isDirectory)
				.filter(folder -> isValidCmsBranch(folder.getFileName().toString()))
				.filter(folder -> !existing.contains(folder.getFileName().toString()))
				.collect(Collectors.toList());
		}

		for (Path folder : obsolete) {
			FileUtils.deleteDirectory(folder.toFile());
			log.info("Deleted portal implementation of CMS branch {}, which no longer exists in Mesh", folder.getFileName());
		}
	}

	/**
	 * Extract the package of the given portal implementation into the targets, if its checksum differs from the given one.
	 *
	 * @param implementation portal implementation as returned by {@link #IMPLEMENTATION_QUERY}
	 * @param cmsBranch global ID of the CMS branch, null for the default portal implementation
	 * @param targets target folders
	 * @param extractedChecksum checksum of the package, which was extracted into the targets before (may be null)
	 * @return the result, or null when the portal implementation does not exist or has no package
	 * @throws IOException when loading or extracting failed
	 */
	private Loaded load(Optional<JsonObject> implementation, String cmsBranch, Map<String, Path> targets, String extractedChecksum)
			throws IOException {
		String project = config.getMeshProject();
		String keyword = config.getPortalImplementation();
		String location = cmsBranch == null ? String.format("Mesh project %s", project)
			: String.format("Mesh project %s for CMS branch %s", project, cmsBranch);
		String fallback = cmsBranch == null ? "using local files" : "using the default portal implementation";

		if (!implementation.isPresent()) {
			if (cmsBranch == null) {
				log.warn("Portal implementation {} (schema {}) not found in {}, {}", keyword, config.getImplementationSchema(), location, fallback);
			} else {
				log.debug("Portal implementation {} (schema {}) not found in {}, {}", keyword, config.getImplementationSchema(), location, fallback);
			}
			return null;
		}

		JsonObject node = implementation.get();
		String uuid = node.getString("uuid");
		JsonObject packageField = Optional.ofNullable(node.getJsonObject("fields"))
			.map(fields -> fields.getJsonObject(FIELD_PACKAGE))
			.orElse(null);

		if (packageField == null || StringUtils.isBlank(packageField.getString("binaryUuid"))) {
			log.warn("Portal implementation {} ({}) in {} has no package, {}", keyword, uuid, location, fallback);
			return null;
		}

		String checksum = packageField.getString("sha512sum");

		if (checksum != null && checksum.equals(extractedChecksum)) {
			log.debug("Portal implementation {} in {} is unchanged", keyword, location);
			return new Loaded(false, checksum);
		}

		log.info("Downloading package {} of portal implementation {} ({}) from {}", packageField.getString("fileName"), keyword, uuid, location);

		try (MeshBinaryResponse download = meshClient.downloadBinaryField(project, uuid, node.getString("language"), FIELD_PACKAGE,
				new VersioningParametersImpl().published()).blockingGet()) {
			extractor.extract(download.getStream(), targets);
		}

		return new Loaded(true, checksum);
	}

	/**
	 * Find the published implementation nodes with the configured keyword among the children of the project root node
	 * (default branch), using a GraphQL query filtering by schema name and keyword.
	 *
	 * @return the nodes as returned by {@link #IMPLEMENTATION_QUERY}
	 * @throws IOException when the query returned errors
	 */
	private JsonArray findImplementations() throws IOException {
		String keyword = config.getPortalImplementation();
		// The schema filter takes an enum value and the fragment a type name, so the schema name cannot be a variable.
		GraphQLRequest request = new GraphQLRequest()
			.setQuery(IMPLEMENTATION_QUERY.replace(SCHEMA_PLACEHOLDER, config.getImplementationSchema()))
			.setVariables(new JsonObject().put("keyword", keyword));
		GraphQLResponse response = meshClient.graphql(config.getMeshProject(), request, new VersioningParametersImpl().published()).blockingGet();

		if (response.getErrors() != null && !response.getErrors().isEmpty()) {
			throw new IOException(String.format("Could not load portal implementation %s: %s", keyword,
				response.getErrors().stream().map(GraphQLError::getMessage).collect(Collectors.joining(", "))));
		}

		return Optional.ofNullable(response.getData())
			.map(data -> data.getJsonObject("rootNode"))
			.map(rootNode -> rootNode.getJsonObject("children"))
			.map(children -> children.getJsonArray("elements"))
			.orElseGet(JsonArray::new);
	}

	/**
	 * Select the portal implementation of the given CMS branch.
	 *
	 * @param implementations portal implementations as returned by {@link #findImplementations()}
	 * @param cmsBranch global ID of the CMS branch, null for the default portal implementation (empty field {@value #FIELD_BRANCH})
	 * @return the portal implementation
	 */
	private Optional<JsonObject> select(JsonArray implementations, String cmsBranch) {
		String branch = StringUtils.defaultString(cmsBranch);
		List<JsonObject> matches = implementations.stream()
			.filter(JsonObject.class::isInstance)
			.map(JsonObject.class::cast)
			.filter(node -> branch.equals(branchOf(node)))
			.collect(Collectors.toList());

		if (matches.isEmpty()) {
			return Optional.empty();
		}

		JsonObject first = matches.get(0);

		if (matches.size() > 1) {
			log.warn("Found {} portal implementations with keyword {}, using {}", matches.size(), config.getPortalImplementation(),
				first.getString("uuid"));
		}

		return Optional.of(first);
	}

	/**
	 * Get the value of the field {@value #FIELD_BRANCH} of the portal implementation.
	 *
	 * @param implementation portal implementation as returned by {@link #IMPLEMENTATION_QUERY}
	 * @return global ID of the CMS branch, empty for the default portal implementation
	 */
	private static String branchOf(JsonObject implementation) {
		return Optional.ofNullable(implementation.getJsonObject("fields"))
			.map(fields -> fields.getString(FIELD_BRANCH))
			.orElse("");
	}

	/**
	 * Get the target folders for the folders of the package.
	 *
	 * @return map of package folder names to the configured paths
	 */
	Map<String, Path> getTargets() {
		// Static files go to static.implementationPath and not to static.path, so that the static files of the portal
		// instance are kept (both are served)
		return ImplementationPaths.of(config).targets();
	}

	/**
	 * Result of {@link #load(Optional, String, Map, String)}.
	 *
	 * @param updated whether the package was extracted
	 * @param checksum checksum of the package (may be null)
	 */
	private record Loaded(boolean updated, String checksum) {
	}
}
