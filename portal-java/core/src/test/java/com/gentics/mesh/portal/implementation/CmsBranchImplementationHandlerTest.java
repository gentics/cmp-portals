package com.gentics.mesh.portal.implementation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.gentics.mesh.core.rest.branch.BranchResponse;
import com.gentics.mesh.portal.AbstractPortalTest;
import com.gentics.mesh.portal.TestRoutingContext;
import com.gentics.mesh.portal.api.queries.QueryStore;
import com.gentics.mesh.portal.context.PortalRoutingContext;

/**
 * Test cases for {@link CmsBranchImplementationHandler}.
 */
public class CmsBranchImplementationHandlerTest extends AbstractPortalTest {

	private static final String CMS_BRANCH = "A547.12345";

	private BranchResponse main;
	private PortalImplementationService service;
	private Path dir;

	@Before
	public void setupService() throws Exception {
		main = branch("main", "host");
		service = mock(PortalImplementationService.class);
		dir = Files.createTempDirectory("cms-branch-implementation");
	}

	@After
	public void deleteDir() {
		FileUtils.deleteQuietly(dir.toFile());
	}

	/**
	 * Test that requests without the parameter are not changed.
	 */
	@Test
	public void testNoParameter() throws Exception {
		when(service.isEnabled()).thenReturn(true);
		TestRoutingContext rc = handle("", true);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(main);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isNull();
		verify(service, never()).syncBranch(any(), anyBoolean());
	}

	/**
	 * Test that a parameter, which is no valid global ID of a CMS branch, is ignored.
	 */
	@Test
	public void testInvalidParameter() throws Exception {
		when(service.isEnabled()).thenReturn(true);

		for (String invalid : new String[] { "..", "../A547.1", "A547/1", ".hidden", "A547.1%00" }) {
			TestRoutingContext rc = handle(CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + invalid, true);

			assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths for " + invalid).isNull();
		}

		verify(service, never()).syncBranch(any(), anyBoolean());
	}

	/**
	 * Test that nothing is loaded, when no portal implementation is configured.
	 */
	@Test
	public void testNoImplementation() throws Exception {
		when(service.isEnabled()).thenReturn(false);
		TestRoutingContext rc = handle(CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH, true);

		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isNull();
		verify(service, never()).syncBranch(any(), anyBoolean());
	}

	/**
	 * Test that the default implementation is used, when there is no portal implementation for the CMS branch.
	 */
	@Test
	public void testBranchWithoutImplementation() throws Exception {
		when(service.isEnabled()).thenReturn(true);
		when(service.syncBranch(CMS_BRANCH, true)).thenReturn(Optional.empty());
		TestRoutingContext rc = handle(CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH, true);
		QueryStore defaultStore = mock(QueryStore.class);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(main);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isNull();
		assertThat(PortalRoutingContext.wrap(rc).getQueryStore(defaultStore)).as("Query store").isSameAs(defaultStore);
		verify(service).syncBranch(CMS_BRANCH, true);
	}

	/**
	 * Test that the folders of the portal implementation of the CMS branch are used, that queries are loaded from its
	 * query folder, and that the selected branch is kept for loading the content.
	 */
	@Test
	public void testBranchImplementation() throws Exception {
		ImplementationPaths paths = ImplementationPaths.under(dir);
		Files.createDirectories(paths.queries());
		Files.writeString(paths.queries().resolve("loadNavigation.graphql"), "{ branchNavigation }");

		when(service.isEnabled()).thenReturn(true);
		when(service.syncBranch(CMS_BRANCH, true)).thenReturn(Optional.of(paths));
		TestRoutingContext rc = handle(CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH, true);
		PortalRoutingContext prc = PortalRoutingContext.wrap(rc);

		assertThat(prc.getBranch()).as("Branch").isSameAs(main);
		assertThat(prc.getImplementationPaths()).as("Implementation paths").isEqualTo(paths);
		assertThat(prc.getQueryStore(mock(QueryStore.class)).getNavigationQuery()).as("Navigation query").isEqualTo("{ branchNavigation }");
	}

	/**
	 * Test that requests for static files do not force the synchronization.
	 */
	@Test
	public void testStatic() throws Exception {
		ImplementationPaths paths = ImplementationPaths.under(dir);

		when(service.isEnabled()).thenReturn(true);
		when(service.syncBranch(CMS_BRANCH, false)).thenReturn(Optional.of(paths));
		TestRoutingContext rc = handle(CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH, false);

		verify(service).syncBranch(CMS_BRANCH, false);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isEqualTo(paths);
	}

	/**
	 * Let the handler handle a request with the given query, after {@link #main} was selected.
	 *
	 * @param query query string
	 * @param preview true for a preview request, false for a static file request
	 * @return routing context after the handler called next()
	 */
	private TestRoutingContext handle(String query, boolean preview) throws Exception {
		TestRoutingContext rc = mockRoutingContext("", query);
		PortalRoutingContext.wrap(rc).setBranch(main);

		CmsBranchImplementationHandler handler = new CmsBranchImplementationHandler(config, service);

		if (preview) {
			handler.handlePreview(rc);
		} else {
			handler.handleStatic(rc);
		}

		assertThat(rc.await()).as("Routing context was ended").isTrue();
		verify(rc).next();
		verify(rc, never()).fail(any(Throwable.class));

		return rc;
	}
}
