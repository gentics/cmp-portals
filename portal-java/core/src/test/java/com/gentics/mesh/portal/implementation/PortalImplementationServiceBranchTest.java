package com.gentics.mesh.portal.implementation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.commons.io.FileUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.gentics.mesh.core.rest.graphql.GraphQLError;
import com.gentics.mesh.core.rest.graphql.GraphQLResponse;
import com.gentics.mesh.portal.AbstractPortalTest;
import com.gentics.mesh.rest.client.MeshBinaryResponse;
import com.gentics.mesh.rest.client.MeshRequest;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Test cases for loading the portal implementations of CMS branches (nodes with the global ID of the CMS branch in the
 * field {@value PortalImplementationService#FIELD_BRANCH}) and for deleting the folders of CMS branches, which have no
 * portal implementation anymore.
 */
public class PortalImplementationServiceBranchTest extends AbstractPortalTest {

	private static final String BRANCH = "A547.1";

	private static final String OTHER_BRANCH = "A547.2";

	private static final String DEFAULT_UUID = "00000000000000000000000000000000";

	private static final String BRANCH_UUID = "00000000000000000000000000000001";

	private static final String OTHER_BRANCH_UUID = "00000000000000000000000000000002";

	private Path dir;

	private PortalImplementationService service;

	/** Implementation nodes returned by the mocked GraphQL query. */
	private List<JsonObject> nodes = new ArrayList<>();

	/** Errors returned by the mocked GraphQL query. */
	private List<GraphQLError> errors = null;

	@Before
	public void setupService() throws Exception {
		dir = Files.createTempDirectory("branch-implementations");
		config.setPortalImplementation("my-impl");
		config.setBranchImplementationsPath(dir.toString());
		// folders of the default portal implementation (so that nothing is extracted into the module folder)
		config.setTemplatesPath(dir.resolve(".default/templates").toString());
		config.setQueryPath(dir.resolve(".default/queries").toString());
		config.setI18nPath(dir.resolve(".default/i18n").toString());
		config.getStaticHandlerOptions().setImplementationPath(dir.resolve(".default/static").toString());

		service = new PortalImplementationService(config, clientMock, mockEventbus(), vertx);
		mockMesh();
	}

	@After
	public void deleteDir() {
		FileUtils.deleteQuietly(dir.toFile());
	}

	/**
	 * Test that the portal implementation with the global ID of the CMS branch is loaded for the CMS branch.
	 */
	@Test
	public void testSelectBranchImplementation() throws Exception {
		nodes.add(node(DEFAULT_UUID, ""));
		nodes.add(node(OTHER_BRANCH_UUID, OTHER_BRANCH));
		nodes.add(node(BRANCH_UUID, BRANCH));

		assertThat(service.syncBranch(BRANCH, true)).as("Paths").contains(service.getBranchPaths(BRANCH));
		assertThat(dir.resolve(BRANCH).resolve("templates/page.hbs")).as("Extracted file").hasContent(BRANCH_UUID);
		verify(clientMock).downloadBinaryField(anyString(), eq(BRANCH_UUID), anyString(), anyString(), any());
		verify(clientMock, times(1)).downloadBinaryField(anyString(), anyString(), anyString(), anyString(), any());
	}

	/**
	 * Test that nothing is loaded for a CMS branch without portal implementation (the default one is used).
	 */
	@Test
	public void testBranchWithoutImplementation() throws Exception {
		nodes.add(node(DEFAULT_UUID, ""));
		nodes.add(node(OTHER_BRANCH_UUID, OTHER_BRANCH));

		assertThat(service.syncBranch(BRANCH, true)).as("Paths").isEmpty();
		assertThat(dir.resolve(BRANCH)).as("Folder of the CMS branch").doesNotExist();
		verify(clientMock, never()).downloadBinaryField(anyString(), anyString(), anyString(), anyString(), any());
	}

	/**
	 * Test that invalid global IDs are rejected without asking Mesh.
	 */
	@Test
	public void testInvalidBranch() throws Exception {
		nodes.add(node(BRANCH_UUID, ".."));

		for (String invalid : new String[] { "..", "../" + BRANCH, BRANCH + "/x", ".hidden", "", BRANCH + "\u0000" }) {
			assertThat(service.syncBranch(invalid, true)).as("Paths for " + invalid).isEmpty();
		}
		assertThat(service.syncBranch(null, true)).as("Paths for null").isEmpty();
		verify(clientMock, never()).graphql(anyString(), any(), any());
	}

	/**
	 * Test that the default portal implementation is the one with an empty (or missing) field branch: when only portal
	 * implementations of CMS branches exist, nothing is loaded.
	 */
	@Test
	public void testDefaultIgnoresBranchImplementations() throws Exception {
		nodes.add(node(BRANCH_UUID, BRANCH));

		service.synchronize().blockingAwait();

		verify(clientMock, never()).downloadBinaryField(anyString(), anyString(), anyString(), anyString(), any());
	}

	/**
	 * Test that the synchronization deletes the folders of CMS branches without portal implementation, and keeps the
	 * other folders and files.
	 */
	@Test
	public void testCleanup() throws Exception {
		folder(BRANCH);
		folder(OTHER_BRANCH);
		Files.createDirectories(dir.resolve(".hidden"));
		Files.writeString(dir.resolve("file.txt"), "content");
		nodes.add(node(BRANCH_UUID, BRANCH));

		service.synchronize().blockingAwait();

		assertThat(dir.resolve(BRANCH).resolve("templates/page.hbs")).as("File of existing CMS branch").exists();
		assertThat(dir.resolve(OTHER_BRANCH)).as("Folder of removed CMS branch").doesNotExist();
		assertThat(dir.resolve(".hidden")).as("Folder with invalid name").exists();
		assertThat(dir.resolve("file.txt")).as("File").exists();
	}

	/**
	 * Test that nothing is deleted, when the portal implementations cannot be loaded.
	 */
	@Test
	public void testNothingDeletedOnError() throws Exception {
		folder(BRANCH);
		GraphQLError error = mock(GraphQLError.class);
		when(error.getMessage()).thenReturn("Mesh error");
		errors = List.of(error);

		assertThatThrownBy(() -> service.synchronize().blockingAwait()).as("Synchronization error").hasMessageContaining("Mesh error");

		assertThat(dir.resolve(BRANCH)).as("Folder of CMS branch").exists();
	}

	/**
	 * Test that the portal implementation of a CMS branch is extracted again, after its folder was deleted (the service
	 * must forget the synchronization of the CMS branch).
	 */
	@Test
	public void testSyncAfterCleanup() throws Exception {
		nodes.add(node(BRANCH_UUID, BRANCH));

		assertThat(service.syncBranch(BRANCH, false)).as("Paths after first sync").isPresent();
		assertThat(dir.resolve(BRANCH).resolve("templates/page.hbs")).as("Extracted file").exists();

		nodes.clear();
		service.synchronize().blockingAwait();
		assertThat(dir.resolve(BRANCH)).as("Folder of removed CMS branch").doesNotExist();
		assertThat(service.syncBranch(BRANCH, false)).as("Paths without portal implementation").isEmpty();

		nodes.add(node(BRANCH_UUID, BRANCH));
		service.synchronize().blockingAwait();
		assertThat(service.syncBranch(BRANCH, false)).as("Paths after second sync").isPresent();
		assertThat(dir.resolve(BRANCH).resolve("templates/page.hbs")).as("Extracted file after second sync").exists();
		verify(clientMock, times(2)).downloadBinaryField(anyString(), eq(BRANCH_UUID), anyString(), anyString(), any());
	}

	/**
	 * Create the folder of a CMS branch with a template.
	 */
	private void folder(String cmsBranch) throws IOException {
		Path templates = Files.createDirectories(dir.resolve(cmsBranch).resolve("templates"));
		Files.writeString(templates.resolve("page.hbs"), "page");
	}

	/**
	 * Create an implementation node (as returned by the GraphQL query), whose package contains the template
	 * templates/page.hbs with the uuid of the node as content.
	 */
	private static JsonObject node(String uuid, String cmsBranch) {
		return new JsonObject()
			.put("uuid", uuid)
			.put("language", "en")
			.put("fields", new JsonObject()
				.put(PortalImplementationService.FIELD_BRANCH, cmsBranch)
				.put(PortalImplementationService.FIELD_PACKAGE,
					new JsonObject().put("binaryUuid", "binary" + uuid).put("fileName", "impl.zip").put("sha512sum", "checksum" + uuid)));
	}

	/**
	 * Let Mesh return {@link #nodes} (or {@link #errors}) for the GraphQL query and a package for each node.
	 */
	@SuppressWarnings("unchecked")
	private void mockMesh() {
		when(clientMock.graphql(anyString(), any(), any())).thenAnswer(invocation -> {
			GraphQLResponse graphql = new GraphQLResponse();

			if (errors != null) {
				graphql.setErrors(errors);
			} else {
				graphql.setData(new JsonObject().put("rootNode",
					new JsonObject().put("children", new JsonObject().put("elements", new JsonArray(new ArrayList<>(nodes))))));
			}

			MeshRequest<GraphQLResponse> request = mock(MeshRequest.class);
			when(request.blockingGet()).thenReturn(graphql);
			return request;
		});

		when(clientMock.downloadBinaryField(anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(invocation -> {
			byte[] zip = zip("templates/page.hbs", invocation.getArgument(1, String.class));
			MeshBinaryResponse binary = mock(MeshBinaryResponse.class);
			when(binary.getStream()).thenReturn(new ByteArrayInputStream(zip));
			MeshRequest<MeshBinaryResponse> download = mock(MeshRequest.class);
			when(download.blockingGet()).thenReturn(binary);
			return download;
		});
	}

	/**
	 * Create a zip file with one entry.
	 */
	private static byte[] zip(String name, String content) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();

		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry(name));
			zip.write(content.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}

		return out.toByteArray();
	}
}
