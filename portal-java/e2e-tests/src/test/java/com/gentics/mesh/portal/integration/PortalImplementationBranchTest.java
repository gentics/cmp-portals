package com.gentics.mesh.portal.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.commons.io.FileUtils;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

import com.gentics.mesh.core.rest.node.NodeCreateRequest;
import com.gentics.mesh.core.rest.node.NodeResponse;
import com.gentics.mesh.core.rest.node.field.impl.StringFieldImpl;
import com.gentics.mesh.core.rest.schema.impl.BinaryFieldSchemaImpl;
import com.gentics.mesh.core.rest.schema.impl.SchemaCreateRequest;
import com.gentics.mesh.core.rest.schema.impl.SchemaReferenceImpl;
import com.gentics.mesh.core.rest.schema.impl.StringFieldSchemaImpl;
import com.gentics.mesh.importer.helper.ImportUtils;
import com.gentics.mesh.portal.DefaultPortalConfig;
import com.gentics.mesh.portal.PortalTestSetting;
import com.gentics.mesh.portal.ResponseWithBody;
import com.gentics.mesh.portal.TestData;
import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.implementation.CmsBranchImplementationHandler;
import com.gentics.mesh.portal.tests.AbstractEndToEndTest;
import com.gentics.mesh.rest.client.MeshRestClient;

import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import io.vertx.reactivex.core.http.HttpClientRequest;

/**
 * Test using the portal implementation of a CMS branch, which the CMS publishes as additional node with the global ID
 * of the CMS branch in the field "branch", for preview requests and static files with the query parameter
 * {@value CmsBranchImplementationHandler#CMS_BRANCH_PARAMETER}.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@PortalTestSetting(meshImage = "docker.gentics.com/gentics/mesh-hsqldb", defaultLanguage = "de", testData = TestData.REF, configProvider = PortalImplementationBranchTest.Config.class)
public class PortalImplementationBranchTest extends AbstractEndToEndTest {

	public static final String KEYWORD = "branch-impl";

	public static final String CMS_BRANCH = "A547.4711";

	public static final Path BASE_DIR = Paths.get("target", "portal-implementation-branch-test");

	public static final String PAGE_PATH = "/products/navtest.html";

	private static final long TIMEOUT_MS = 30_000;

	/** Template rendering the translation and the breadcrumb entries with the field "branchQuery" (only set by the query of the branch). */
	private static final String TEMPLATE = " {{i18n \"greeting\"}}|{{#each node.breadcrumb}}[{{branchQuery}}]{{/each}}";

	/** Query loading the display names of the breadcrumb as "branchQuery". */
	private static final String BRANCH_QUERY = String.join("\n",
		"query ($path: String, $language: String, $withChildren: Boolean = false) {",
		"  node(path: $path) {",
		"    uuid",
		"    breadcrumb(lang: [$language, \"en\"]) { uuid branchQuery: displayName }",
		"    children(lang: [$language]) @include(if: $withChildren) { elements { uuid } }",
		"  }",
		"}");

	private static String project;

	private static NodeResponse branchImplementation;

	/**
	 * Portal configuration using the portal implementation {@link #KEYWORD} and separate directories.
	 */
	public static class Config implements Supplier<PortalConfig> {
		@Override
		public PortalConfig get() {
			PortalConfig config = new DefaultPortalConfig().get();
			config.setPortalImplementation(KEYWORD);
			config.setTemplatesPath(BASE_DIR.resolve("templates").toString());
			config.setQueryPath(BASE_DIR.resolve("queries").toString());
			config.setI18nPath(BASE_DIR.resolve("i18n").toString());
			config.setBranchImplementationsPath(BASE_DIR.resolve("branches").toString());
			config.getStaticHandlerOptions().setPath(BASE_DIR.resolve("static").toString());
			config.getStaticHandlerOptions().setImplementationPath(BASE_DIR.resolve("implementation-static").toString());
			return config;
		}
	}

	/**
	 * Create the default implementation and a different implementation for the CMS branch (like the CMS does it).
	 */
	@BeforeClass
	public static void setupImplementations() throws Exception {
		MeshRestClient client = portal.meshServer().client();
		project = TestData.REF.projectName();

		FileUtils.deleteDirectory(BASE_DIR.toFile());
		Files.createDirectories(BASE_DIR.resolve("static"));
		Files.writeString(BASE_DIR.resolve("static/instance.css"), "instance");

		SchemaCreateRequest schema = new SchemaCreateRequest();
		schema.setName(TestData.REF.schemaPrefix() + "_implementation");
		schema.setDisplayField("name");
		schema.setContainer(false);
		schema.addField(new StringFieldSchemaImpl().setName("keyword"));
		schema.addField(new StringFieldSchemaImpl().setName("name"));
		schema.addField(new StringFieldSchemaImpl().setName("branch"));
		schema.addField(new BinaryFieldSchemaImpl().setName("package"));
		ImportUtils.createSchemas(client, List.of(schema), project).blockingAwait();

		// default implementation
		createImplementation(zip(
			"templates/branchtest.hbs", "default" + TEMPLATE,
			"i18n/portal_de.yml", "greeting: Hallo",
			"static/impl.css", "default css",
			"static/onlydefault.css", "default only"), "");
		waitFor(() -> Files.isRegularFile(BASE_DIR.resolve("templates/branchtest.hbs")), "Default implementation extracted");

		// implementation of the CMS branch
		branchImplementation = createImplementation(zip(
			"templates/branchtest.hbs", "branch" + TEMPLATE,
			"queries/loadByPath.graphql", BRANCH_QUERY,
			"i18n/portal_de.yml", "greeting: Hallo Zweig",
			"static/impl.css", "branch css"), CMS_BRANCH);
	}

	/**
	 * Test that a preview with the CMS branch renders the template, translation and query of the implementation of the
	 * CMS branch.
	 */
	@Test
	public void test1PreviewInBranch() throws Exception {
		String body = waitForPreview(CMS_BRANCH, content -> content.startsWith("branch"));

		assertThat(body).as("Preview in branch").startsWith("branch Hallo Zweig|").containsPattern("\\[[^\\]]+\\]");

		Path branchDir = BASE_DIR.resolve("branches").resolve(CMS_BRANCH);
		assertThat(branchDir.resolve("templates/branchtest.hbs")).as("Extracted template").hasContent("branch" + TEMPLATE);
		assertThat(BASE_DIR.resolve("templates/branchtest.hbs")).as("Default template").hasContent("default" + TEMPLATE);
	}

	/**
	 * Test that a preview without CMS branch, or with a CMS branch without implementation, uses the default implementation.
	 */
	@Test
	public void test2PreviewWithoutBranch() throws Exception {
		for (String cmsBranch : new String[] { null, "unknown" }) {
			String body = preview(cmsBranch);

			assertThat(body).as("Preview with CMS branch " + cmsBranch).startsWith("default Hallo|").contains("[]");
		}
	}

	/**
	 * Test that static files are served from the implementation of the CMS branch, falling back to the default
	 * implementation and the files of the portal instance.
	 */
	@Test
	public void test3StaticFiles() throws Exception {
		String query = "?" + CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + CMS_BRANCH;

		assertStatic("/static/impl.css" + query, "branch css");
		assertStatic("/static/onlydefault.css" + query, "default only");
		assertStatic("/static/instance.css" + query, "instance");
		assertStatic("/static/impl.css", "default css");
		assertStatic("/static/impl.css?" + CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=unknown", "default css");
	}

	/**
	 * Test that a changed implementation of the CMS branch is used by the next preview.
	 */
	@Test
	public void test4ChangedImplementation() throws Exception {
		updatePackage(branchImplementation, zip(
			"templates/branchtest.hbs", "changed" + TEMPLATE,
			"i18n/portal_de.yml", "greeting: Hallo neu"));

		String body = waitForPreview(CMS_BRANCH, content -> content.startsWith("changed"));

		assertThat(body).as("Preview in branch").startsWith("changed Hallo neu|").contains("[]");
		assertThat(preview(null)).as("Preview without branch").startsWith("default Hallo|");
	}

	/**
	 * Test that the folder of the CMS branch is deleted, after the implementation of the CMS branch was deleted in Mesh,
	 * and that the default implementation is used for the CMS branch afterwards.
	 */
	@Test
	public void test5DeletedImplementation() throws Exception {
		Path branchDir = BASE_DIR.resolve("branches").resolve(CMS_BRANCH);
		assertThat(branchDir).as("Folder of the CMS branch before deletion").isDirectory();

		portal.meshServer().client().deleteNode(project, branchImplementation.getUuid()).blockingAwait();

		waitFor(() -> !Files.exists(branchDir), "Folder of the CMS branch deleted");
		assertThat(preview(CMS_BRANCH)).as("Preview in branch after deletion").startsWith("default Hallo|");
		assertThat(BASE_DIR.resolve("templates/branchtest.hbs")).as("Default template").hasContent("default" + TEMPLATE);
	}

	/**
	 * Post a preview of the page and return the response body.
	 *
	 * @param cmsBranch CMS branch global ID (may be null)
	 * @return response body
	 */
	private String preview(String cmsBranch) {
		String uri = "/api/preview" + PAGE_PATH;

		if (cmsBranch != null) {
			uri += "?" + CmsBranchImplementationHandler.CMS_BRANCH_PARAMETER + "=" + cmsBranch;
		}

		JsonObject node = new JsonObject()
			.put("language", "de")
			.put("schema", new JsonObject().put("name", TestData.REF.schemaPrefix() + "_content"))
			.put("fields", new JsonObject()
				.put("templateName", "branchtest")
				.put("contenttype", "text/html")
				.put("name", "Preview"));
		HttpClientRequest request = portal.portalClient().rxRequest(HttpMethod.POST, uri).blockingGet();
		request.putHeader("Content-Type", "application/json");
		// Read the body in the same chain, so that it is not lost
		ResponseWithBody response = request.rxSend(node.encode())
			.flatMap(rs -> rs.rxBody().map(body -> new ResponseWithBody(rs, body.toString())))
			.blockingGet();

		assertThat(response.getResponse().statusCode()).as("Status of preview " + uri + ": " + response.getBody()).isEqualTo(200);

		return response.getBody();
	}

	/**
	 * Repeat the preview, until the body matches (the implementation may not yet be published completely).
	 */
	private String waitForPreview(String cmsBranch, Predicate<String> expected) throws Exception {
		long end = System.currentTimeMillis() + TIMEOUT_MS;
		String body = preview(cmsBranch);

		while (!expected.test(body) && System.currentTimeMillis() < end) {
			Thread.sleep(200);
			body = preview(cmsBranch);
		}

		return body;
	}

	private void assertStatic(String uri, String expected) {
		ResponseWithBody response = getResponseWithBody(portal.portalClient().rxRequest(HttpMethod.GET, uri).blockingGet());

		assertThat(response.getResponse().statusCode()).as("Status of " + uri).isEqualTo(200);
		assertThat(response.getBody()).as("Body of " + uri).isEqualTo(expected);
	}

	/**
	 * Create an implementation node with the given package and value of the field "branch".
	 */
	private static NodeResponse createImplementation(byte[] zip, String cmsBranch) {
		MeshRestClient client = portal.meshServer().client();
		String rootUuid = client.findProjectByName(project).blockingGet().getRootNode().getUuid();
		NodeCreateRequest request = new NodeCreateRequest();

		request.setParentNodeUuid(rootUuid);
		request.setSchema(new SchemaReferenceImpl().setName(TestData.REF.schemaPrefix() + "_implementation"));
		request.setLanguage("en");
		request.getFields().put("keyword", new StringFieldImpl().setString(KEYWORD));
		request.getFields().put("name", new StringFieldImpl().setString("Implementation " + KEYWORD + " " + cmsBranch));
		request.getFields().put("branch", new StringFieldImpl().setString(cmsBranch));

		NodeResponse node = client.createNode(project, request).blockingGet();

		return updatePackage(node, zip);
	}

	/**
	 * Upload a new package to the node and publish it.
	 */
	private static NodeResponse updatePackage(NodeResponse node, byte[] zip) {
		MeshRestClient client = portal.meshServer().client();
		NodeResponse current = client.findNodeByUuid(project, node.getUuid()).blockingGet();
		NodeResponse updated = client.updateNodeBinaryField(project, node.getUuid(), "en", current.getVersion(), "package",
			new ByteArrayInputStream(zip), zip.length, "implementation.zip", "application/zip", false).blockingGet();

		client.publishNode(project, node.getUuid()).blockingGet();

		return updated;
	}

	private static void waitFor(java.util.concurrent.Callable<Boolean> condition, String description) throws Exception {
		long end = System.currentTimeMillis() + TIMEOUT_MS;

		while (!condition.call()) {
			assertThat(System.currentTimeMillis()).as(description + " within " + TIMEOUT_MS + " ms").isLessThan(end);
			Thread.sleep(200);
		}
	}

	private static byte[] zip(String... namesAndContents) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();

		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (int i = 0; i < namesAndContents.length; i += 2) {
				zip.putNextEntry(new ZipEntry(namesAndContents[i]));
				zip.write(namesAndContents[i + 1].getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}

		return out.toByteArray();
	}
}
