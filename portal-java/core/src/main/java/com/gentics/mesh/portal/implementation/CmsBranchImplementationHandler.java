package com.gentics.mesh.portal.implementation;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.gentics.mesh.core.rest.branch.BranchResponse;
import com.gentics.mesh.portal.api.branch.BranchProvider;
import com.gentics.mesh.portal.api.queries.QueryStore;
import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.context.PortalRoutingContext;
import com.gentics.mesh.portal.queries.QueryStoreImpl;
import com.gentics.mesh.portal.util.RxUtils;

import io.reactivex.Maybe;
import io.vertx.ext.web.RoutingContext;

/**
 * Handler for requests with the query parameter {@value #CMS_BRANCH_PARAMETER}, which the CMS adds to preview requests
 * and proxied static file requests, when the page is rendered in a CMS branch.
 *
 * <p>
 *     The CMS publishes the portal implementation of a CMS branch into a separate Mesh branch, which is named
 *     <code>[base branch name] cmsbranch [CMS branch global ID]</code> and tagged with
 *     {@link BranchProvider#CMS_BRANCH_TAGFAMILY}:[CMS branch global ID]. The base branch is the branch selected for
 *     the request, or the latest branch, when no branch was selected.
 * </p>
 *
 * <p>
 *     When that Mesh branch exists, it is used as branch of the request (also for loading content), and when it
 *     contains the {@link PortalConfig#getPortalImplementation() configured portal implementation}, its folders are used
 *     for the request (see {@link PortalRoutingContext#setImplementation(ImplementationPaths, QueryStore)}). Otherwise,
 *     the request is handled as if it had no {@value #CMS_BRANCH_PARAMETER} parameter.
 * </p>
 */
@Singleton
public class CmsBranchImplementationHandler {

	private static final Logger log = LoggerFactory.getLogger(CmsBranchImplementationHandler.class);

	/**
	 * Name of the query parameter containing the global ID of the CMS branch.
	 */
	public static final String CMS_BRANCH_PARAMETER = "cmsBranch";

	/**
	 * Infix in the names of the Mesh branches containing the portal implementations of CMS branches.
	 */
	public static final String CMS_BRANCH_NAME_INFIX = " cmsbranch ";

	private final PortalConfig config;
	private final BranchProvider branchProvider;
	private final PortalImplementationService implementationService;

	/** Query stores for the query folders of the portal implementations of CMS branches. */
	private final Map<Path, QueryStore> queryStores = new ConcurrentHashMap<>();

	@Inject
	public CmsBranchImplementationHandler(PortalConfig config, BranchProvider branchProvider, PortalImplementationService implementationService) {
		this.config = config;
		this.branchProvider = branchProvider;
		this.implementationService = implementationService;
	}

	/**
	 * Handle a preview request: the portal implementation is loaded from the Mesh branch, if it changed.
	 *
	 * @param rc routing context
	 */
	public void handlePreview(RoutingContext rc) {
		handle(rc, true);
	}

	/**
	 * Handle a request for a static file: the portal implementation is only loaded from the Mesh branch, if it was not
	 * loaded before (normally, a preview request loaded it).
	 *
	 * @param rc routing context
	 */
	public void handleStatic(RoutingContext rc) {
		handle(rc, false);
	}

	/**
	 * Check whether the request has the query parameter {@value #CMS_BRANCH_PARAMETER}.
	 *
	 * @param rc routing context
	 * @return true when the parameter is set
	 */
	public static boolean hasCmsBranch(RoutingContext rc) {
		return StringUtils.isNotBlank(rc.request().getParam(CMS_BRANCH_PARAMETER));
	}

	/**
	 * Check whether the given branch is the Mesh branch of the CMS branch based on the base branch.
	 *
	 * @param candidate checked branch
	 * @param base base branch
	 * @param cmsBranch global ID of the CMS branch
	 * @return true when the candidate has the expected name and tag
	 */
	public static boolean isCmsBranchOf(BranchResponse candidate, BranchResponse base, String cmsBranch) {
		return StringUtils.equals(candidate.getName(), base.getName() + CMS_BRANCH_NAME_INFIX + cmsBranch)
			&& candidate.getTags() != null
			&& candidate.getTags().stream().anyMatch(tag -> StringUtils.equals(BranchProvider.CMS_BRANCH_TAGFAMILY, tag.getTagFamily())
				&& StringUtils.equals(cmsBranch, tag.getName()));
	}

	/**
	 * Find the Mesh branch of the CMS branch and use it for the request.
	 *
	 * @param rc routing context
	 * @param preview true for preview requests
	 */
	private void handle(RoutingContext rc, boolean preview) {
		String cmsBranch = rc.request().getParam(CMS_BRANCH_PARAMETER);

		if (StringUtils.isBlank(cmsBranch)) {
			rc.next();
			return;
		}

		PortalRoutingContext prc = PortalRoutingContext.wrap(rc);
		BranchResponse selected = prc.getBranch();
		Maybe<BranchResponse> base = selected != null ? Maybe.just(selected)
			: branchProvider.findBranch(branch -> Boolean.TRUE.equals(branch.getLatest()));

		base.flatMap(baseBranch -> branchProvider.findBranch(candidate -> isCmsBranchOf(candidate, baseBranch, cmsBranch)))
			.observeOn(RxUtils.scheduler(rc))
			.subscribe(meshBranch -> useBranch(prc, meshBranch, preview), rc::fail, () -> {
				log.debug("No Mesh branch found for CMS branch {}, ignoring the parameter {}", cmsBranch, CMS_BRANCH_PARAMETER);
				rc.next();
			});
	}

	/**
	 * Use the given Mesh branch and its portal implementation (if it contains one) for the request.
	 *
	 * @param prc routing context
	 * @param meshBranch Mesh branch of the CMS branch
	 * @param preview true for preview requests
	 */
	private void useBranch(PortalRoutingContext prc, BranchResponse meshBranch, boolean preview) {
		log.debug("Using Mesh branch {} for request", meshBranch.getName());
		prc.setBranch(meshBranch);

		if (!implementationService.isEnabled()) {
			prc.next();
			return;
		}

		prc.vertx().executeBlocking(() -> implementationService.syncBranch(meshBranch, preview), false).onComplete(result -> {
			if (result.failed()) {
				prc.fail(result.cause());
				return;
			}

			result.result().ifPresent(paths -> prc.setImplementation(paths, queryStore(paths)));
			prc.next();
		});
	}

	/**
	 * Get the query store for the queries of the given portal implementation.
	 *
	 * @param paths folders of the portal implementation
	 * @return query store
	 */
	private QueryStore queryStore(ImplementationPaths paths) {
		return queryStores.computeIfAbsent(paths.queries().toAbsolutePath(), path -> {
			QueryStore queryStore = QueryStoreImpl.forPath(config, path);

			if (config.getCachingOptions() != null && !config.getCachingOptions().isEnabled()) {
				queryStore.disableCache();
			}

			return queryStore;
		});
	}
}
