package com.gentics.mesh.portal.implementation;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.inject.Inject;
import javax.inject.Singleton;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.gentics.mesh.portal.api.queries.QueryStore;
import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.context.PortalRoutingContext;
import com.gentics.mesh.portal.queries.QueryStoreImpl;

import io.vertx.ext.web.RoutingContext;

/**
 * Handler for requests with the query parameter {@value #CMS_BRANCH_PARAMETER}, which the CMS adds to preview requests
 * and proxied static file requests, when the page is rendered in a CMS branch.
 *
 * <p>
 *     The CMS publishes the portal implementation of a CMS branch as an additional node with the global ID of the CMS
 *     branch in its field {@value PortalImplementationService#FIELD_BRANCH}. When it exists, its folders are used for
 *     the request (see {@link PortalRoutingContext#setImplementation(ImplementationPaths, QueryStore)}). The content is
 *     loaded from the branch selected for the request. Otherwise (or when the parameter is no valid global ID), the
 *     request is handled as if it had no {@value #CMS_BRANCH_PARAMETER} parameter.
 * </p>
 */
@Singleton
public class CmsBranchImplementationHandler {

	private static final Logger log = LoggerFactory.getLogger(CmsBranchImplementationHandler.class);

	/**
	 * Name of the query parameter containing the global ID of the CMS branch.
	 */
	public static final String CMS_BRANCH_PARAMETER = "cmsBranch";

	private final PortalConfig config;
	private final PortalImplementationService implementationService;

	/** Query stores for the query folders of the portal implementations of CMS branches. */
	private final Map<Path, QueryStore> queryStores = new ConcurrentHashMap<>();

	@Inject
	public CmsBranchImplementationHandler(PortalConfig config, PortalImplementationService implementationService) {
		this.config = config;
		this.implementationService = implementationService;
	}

	/**
	 * Handle a preview request: the portal implementation of the CMS branch is loaded from Mesh, if it changed.
	 *
	 * @param rc routing context
	 */
	public void handlePreview(RoutingContext rc) {
		handle(rc, true);
	}

	/**
	 * Handle a request for a static file: the portal implementation of the CMS branch is only loaded from Mesh, if it was not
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
	 * Use the portal implementation of the CMS branch (if it exists) for the request.
	 *
	 * @param rc routing context
	 * @param preview true for preview requests
	 */
	private void handle(RoutingContext rc, boolean preview) {
		String cmsBranch = rc.request().getParam(CMS_BRANCH_PARAMETER);

		if (StringUtils.isBlank(cmsBranch) || !implementationService.isEnabled()) {
			rc.next();
			return;
		}

		if (!PortalImplementationService.isValidCmsBranch(cmsBranch)) {
			log.debug("Invalid CMS branch {}, ignoring the parameter {}", cmsBranch, CMS_BRANCH_PARAMETER);
			rc.next();
			return;
		}

		PortalRoutingContext prc = PortalRoutingContext.wrap(rc);

		prc.vertx().executeBlocking(() -> implementationService.syncBranch(cmsBranch, preview), false).onComplete(result -> {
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
