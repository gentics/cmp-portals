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
import com.gentics.mesh.portal.api.branch.BranchProvider;
import com.gentics.mesh.portal.api.queries.QueryStore;
import com.gentics.mesh.portal.context.PortalRoutingContext;

/**
 * Test cases for {@link CmsBranchImplementationHandler}.
 */
public class CmsBranchImplementationHandlerTest extends AbstractPortalTest {

	private static final String CMS_BRANCH = "A547.12345";

	private BranchResponse main;
	private BranchResponse channel;
	private BranchResponse mainCmsBranch;
	private BranchResponse channelCmsBranch;
	private BranchResponse otherCmsBranch;
	private PortalImplementationService service;
	private Path dir;

	@Before
	public void setupBranches() throws Exception {
		main = branch("main", "host");
		main.setLatest(true);
		channel = branch("channel", "host");
		channel.setLatest(false);
		mainCmsBranch = branch("main cmsbranch " + CMS_BRANCH, "host", tag(BranchProvider.CMS_BRANCH_TAGFAMILY, CMS_BRANCH));
		channelCmsBranch = branch("channel cmsbranch " + CMS_BRANCH, "host", tag(BranchProvider.CMS_BRANCH_TAGFAMILY, CMS_BRANCH));
		// Correct name, but tagged for another CMS branch
		otherCmsBranch = branch("main cmsbranch B", "host", tag(BranchProvider.CMS_BRANCH_TAGFAMILY, "C"));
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
		BranchProvider branchProvider = mockBranchProvider(main, mainCmsBranch);
		TestRoutingContext rc = mockRoutingContext("", "");

		new CmsBranchImplementationHandler(config, branchProvider, service).handlePreview(rc);

		assertThat(rc.await()).as("Routing context was ended").isTrue();
		verify(rc).next();
		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isNull();
		verify(branchProvider, never()).findBranch(any());
		verify(service, never()).syncBranch(any(), anyBoolean());
	}

	/**
	 * Test that the Mesh branch of the CMS branch based on the latest branch is used, when no branch was selected.
	 */
	@Test
	public void testLatestBranch() throws Exception {
		TestRoutingContext rc = handle(null, true, channel, channelCmsBranch, main, mainCmsBranch);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(mainCmsBranch);
	}

	/**
	 * Test that the Mesh branch of the CMS branch based on the selected branch is used.
	 */
	@Test
	public void testSelectedBranch() throws Exception {
		TestRoutingContext rc = handle(channel, true, main, mainCmsBranch, channel, channelCmsBranch);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(channelCmsBranch);
	}

	/**
	 * Test that the request is not changed, when no Mesh branch exists for the CMS branch.
	 */
	@Test
	public void testNotFound() throws Exception {
		TestRoutingContext rc = handle(channel, true, main, mainCmsBranch, channel);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(channel);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isNull();
		verify(service, never()).syncBranch(any(), anyBoolean());
	}

	/**
	 * Test that a branch with the expected name, but without the tag of the CMS branch, is not used.
	 */
	@Test
	public void testWrongTag() throws Exception {
		BranchResponse untagged = branch("main cmsbranch " + CMS_BRANCH, "host");
		BranchResponse wrongTag = branch("main cmsbranch " + CMS_BRANCH, "host", tag(BranchProvider.CMS_BRANCH_TAGFAMILY, "other"));
		TestRoutingContext rc = handle(main, true, main, untagged, wrongTag, otherCmsBranch);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(main);
	}

	/**
	 * Test that only the content branch is switched, when no portal implementation is configured.
	 */
	@Test
	public void testNoImplementation() throws Exception {
		when(service.isEnabled()).thenReturn(false);
		TestRoutingContext rc = handle(main, true, main, mainCmsBranch);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(mainCmsBranch);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isNull();
		verify(service, never()).syncBranch(any(), anyBoolean());
	}

	/**
	 * Test that the default implementation is used, when the Mesh branch does not contain the portal implementation.
	 */
	@Test
	public void testBranchWithoutImplementation() throws Exception {
		when(service.isEnabled()).thenReturn(true);
		when(service.syncBranch(mainCmsBranch, true)).thenReturn(Optional.empty());
		TestRoutingContext rc = handle(main, true, main, mainCmsBranch);
		QueryStore defaultStore = mock(QueryStore.class);

		assertThat(PortalRoutingContext.wrap(rc).getBranch()).as("Branch").isSameAs(mainCmsBranch);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isNull();
		assertThat(PortalRoutingContext.wrap(rc).getQueryStore(defaultStore)).as("Query store").isSameAs(defaultStore);
		verify(service).syncBranch(mainCmsBranch, true);
	}

	/**
	 * Test that the folders of the portal implementation of the Mesh branch are used, and that queries are loaded from
	 * its query folder.
	 */
	@Test
	public void testBranchImplementation() throws Exception {
		ImplementationPaths paths = ImplementationPaths.under(dir);
		Files.createDirectories(paths.queries());
		Files.writeString(paths.queries().resolve("loadNavigation.graphql"), "{ branchNavigation }");

		when(service.isEnabled()).thenReturn(true);
		when(service.syncBranch(mainCmsBranch, true)).thenReturn(Optional.of(paths));
		TestRoutingContext rc = handle(main, true, main, mainCmsBranch);
		PortalRoutingContext prc = PortalRoutingContext.wrap(rc);

		assertThat(prc.getBranch()).as("Branch").isSameAs(mainCmsBranch);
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
		when(service.syncBranch(mainCmsBranch, false)).thenReturn(Optional.of(paths));
		TestRoutingContext rc = mockRoutingContext("", CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH);

		new CmsBranchImplementationHandler(config, mockBranchProvider(main, mainCmsBranch), service).handleStatic(rc);

		assertThat(rc.await()).as("Routing context was ended").isTrue();
		verify(rc).next();
		verify(service).syncBranch(mainCmsBranch, false);
		assertThat(PortalRoutingContext.wrap(rc).getImplementationPaths()).as("Implementation paths").isEqualTo(paths);
	}

	/**
	 * Let the handler handle a preview request with the parameter for {@link #CMS_BRANCH}.
	 *
	 * @param selected branch selected before the handler (may be null)
	 * @param preview true for a preview request
	 * @param branches all branches
	 * @return routing context after the handler called next()
	 */
	private TestRoutingContext handle(BranchResponse selected, boolean preview, BranchResponse... branches) throws Exception {
		TestRoutingContext rc = mockRoutingContext("", CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH);

		if (selected != null) {
			PortalRoutingContext.wrap(rc).setBranch(selected);
		}

		CmsBranchImplementationHandler handler = new CmsBranchImplementationHandler(config, mockBranchProvider(branches), service);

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
