package com.gentics.mesh.portal.implementation;

import static com.gentics.mesh.core.rest.MeshEvent.NODE_DELETED;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_MOVED;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_PUBLISHED;
import static com.gentics.mesh.core.rest.MeshEvent.NODE_UNPUBLISHED;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.stream.Collectors;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.gentics.mesh.core.rest.MeshEvent;
import com.gentics.mesh.core.rest.branch.BranchResponse;
import com.gentics.mesh.core.rest.graphql.GraphQLError;
import com.gentics.mesh.core.rest.graphql.GraphQLRequest;
import com.gentics.mesh.core.rest.graphql.GraphQLResponse;
import com.gentics.mesh.parameter.VersioningParameters;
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
 *     keyword in its field {@value #FIELD_KEYWORD}. Its binary field {@value #FIELD_PACKAGE} contains a zip file, which
 *     is extracted by the {@link PortalImplementationExtractor}.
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
 *     The portal implementation of a CMS branch is published by the CMS into a separate Mesh branch. It is loaded by
 *     {@link #syncBranch(BranchResponse, boolean)} (with the same keyword) from that Mesh branch into a separate folder
 *     per Mesh branch below {@link PortalConfig#getBranchImplementationsPath()}.
 * </p>
 */
@Singleton
public class PortalImplementationService {

	private static final Logger log = LoggerFactory.getLogger(PortalImplementationService.class);

	public static final String FIELD_KEYWORD = "keyword";
	public static final String FIELD_PACKAGE = "package";

	public static final String FOLDER_TEMPLATES = "templates";
	public static final String FOLDER_QUERIES = "queries";
	public static final String FOLDER_I18N = "i18n";
	public static final String FOLDER_STATIC = "static";

	/** Placeholder for the implementation schema name in {@link #IMPLEMENTATION_QUERY}. */
	private static final String SCHEMA_PLACEHOLDER = "%implementationSchema%";

	/** GraphQL query loading the children of the root node with the implementation schema and the given keyword. */
	static final String IMPLEMENTATION_QUERY = String.join("\n",
		"query ($keyword: String) {",
		"  rootNode {",
		"    children(filter: {schema: {is: %implementationSchema%}, fields: {%implementationSchema%: {keyword: {equals: $keyword}}}}) {",
		"      elements {",
		"        uuid",
		"        language",
		"        fields { ... on %implementationSchema% { package { binaryUuid fileName sha512sum } } }",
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

	/** UUIDs of the Mesh branches, which were synchronized by {@link #syncBranch(BranchResponse, boolean)}. */
	private final Set<String> syncedBranches = new HashSet<>();

	/** Checksums of the packages extracted for Mesh branches (by branch UUID). Contains only branches with an extracted package. */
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
		Loaded loaded = load(null, getTargets(), appliedChecksum);

		if (loaded == null || !loaded.updated()) {
			return;
		}

		appliedChecksum = loaded.checksum();
		QueryStoreImpl.invalidateAllCaches();
		vertx.eventBus().publish(PortalEvents.PORTAL_IMPLEMENTATION_UPDATED.address(), keyword);

		log.info("Portal implementation {} was updated", keyword);
	}

	/**
	 * Load the portal implementation from the given Mesh branch (blocking) and extract its package into a folder for this
	 * branch, if it changed since the last synchronization of the branch.
	 *
	 * <p>
	 *     When the package was updated, the query caches and resource bundle caches are invalidated, and
	 *     {@link PortalEvents#PORTAL_IMPLEMENTATION_UPDATED} is published.
	 * </p>
	 *
	 * @param branch Mesh branch
	 * @param force {@code true} to always check for changes, {@code false} to only check, when the branch was not
	 * 		synchronized before
	 * @return the folders of the implementation in this branch, or empty, when no portal implementation is configured,
	 * 		or the branch does not contain the portal implementation
	 */
	public synchronized Optional<ImplementationPaths> syncBranch(BranchResponse branch, boolean force) {
		if (!isEnabled()) {
			return Optional.empty();
		}

		String uuid = branch.getUuid();
		ImplementationPaths paths = getBranchPaths(uuid);

		if (force || !syncedBranches.contains(uuid)) {
			try {
				Loaded loaded = load(branch.getName(), paths.targets(), branchChecksums.get(uuid));

				syncedBranches.add(uuid);

				if (loaded == null) {
					branchChecksums.remove(uuid);
				} else if (loaded.updated()) {
					branchChecksums.put(uuid, loaded.checksum());
					QueryStoreImpl.invalidateAllCaches();
					ResourceBundle.clearCache();
					vertx.eventBus().publish(PortalEvents.PORTAL_IMPLEMENTATION_UPDATED.address(), config.getPortalImplementation());

					log.info("Portal implementation {} in branch {} was updated", config.getPortalImplementation(), branch.getName());
				}
			} catch (Exception e) {
				log.error("Could not load portal implementation {} from branch {}: {}", config.getPortalImplementation(), branch.getName(),
					e.getMessage(), e);
			}
		}

		return branchChecksums.containsKey(uuid) ? Optional.of(paths) : Optional.empty();
	}

	/**
	 * Get the folders of the portal implementation of the Mesh branch with given UUID.
	 *
	 * @param branchUuid Mesh branch UUID
	 * @return folders below {@link PortalConfig#getBranchImplementationsPath()}
	 */
	ImplementationPaths getBranchPaths(String branchUuid) {
		return ImplementationPaths.under(Paths.get(config.getBranchImplementationsPath()).resolve(branchUuid));
	}

	/**
	 * Load the portal implementation from Mesh and extract its package into the targets, if its checksum differs from
	 * the given one.
	 *
	 * @param branchName name of the Mesh branch, null for the default branch
	 * @param targets target folders
	 * @param extractedChecksum checksum of the package, which was extracted into the targets before (may be null)
	 * @return the result, or null when the branch does not contain the implementation, or the implementation has no package
	 * @throws IOException when loading or extracting failed
	 */
	private Loaded load(String branchName, Map<String, Path> targets, String extractedChecksum) throws IOException {
		String project = config.getMeshProject();
		String keyword = config.getPortalImplementation();
		String location = branchName == null ? String.format("Mesh project %s", project)
			: String.format("branch %s of Mesh project %s", branchName, project);
		String fallback = branchName == null ? "using local files" : "using the default portal implementation";
		Optional<JsonObject> implementation = findImplementation(project, keyword, branchName);

		if (!implementation.isPresent()) {
			if (branchName == null) {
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
				versioning(branchName)).blockingGet()) {
			extractor.extract(download.getStream(), targets);
		}

		return new Loaded(true, checksum);
	}

	/**
	 * Get the versioning parameters for the published version in the given branch.
	 *
	 * @param branchName branch name, null for the default branch
	 * @return versioning parameters
	 */
	private static VersioningParameters versioning(String branchName) {
		VersioningParameters parameters = new VersioningParametersImpl().published();

		if (branchName != null) {
			parameters.setBranch(branchName);
		}

		return parameters;
	}

	/**
	 * Find the published implementation node with the given keyword among the children of the project root node,
	 * using a GraphQL query filtering by schema name and keyword.
	 *
	 * @param project Mesh project name
	 * @param keyword implementation keyword
	 * @param branchName Mesh branch name, null for the default branch
	 * @return the node as returned by {@link #IMPLEMENTATION_QUERY}
	 * @throws IOException when the query returned errors
	 */
	private Optional<JsonObject> findImplementation(String project, String keyword, String branchName) throws IOException {
		// The schema filter takes an enum value and the fragment a type name, so the schema name cannot be a variable.
		GraphQLRequest request = new GraphQLRequest()
			.setQuery(IMPLEMENTATION_QUERY.replace(SCHEMA_PLACEHOLDER, config.getImplementationSchema()))
			.setVariables(new JsonObject().put("keyword", keyword));
		GraphQLResponse response = meshClient.graphql(project, request, versioning(branchName)).blockingGet();

		if (response.getErrors() != null && !response.getErrors().isEmpty()) {
			throw new IOException(String.format("Could not load portal implementation %s: %s", keyword,
				response.getErrors().stream().map(GraphQLError::getMessage).collect(Collectors.joining(", "))));
		}

		JsonArray matches = Optional.ofNullable(response.getData())
			.map(data -> data.getJsonObject("rootNode"))
			.map(rootNode -> rootNode.getJsonObject("children"))
			.map(children -> children.getJsonArray("elements"))
			.orElseGet(JsonArray::new);

		if (matches.isEmpty()) {
			return Optional.empty();
		}

		JsonObject first = matches.getJsonObject(0);

		if (matches.size() > 1) {
			log.warn("Found {} portal implementations with keyword {}, using {}", matches.size(), keyword, first.getString("uuid"));
		}

		return Optional.of(first);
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
	 * Result of {@link #load(String, Map, String)}.
	 *
	 * @param updated whether the package was extracted
	 * @param checksum checksum of the package (may be null)
	 */
	private record Loaded(boolean updated, String checksum) {
	}
}
