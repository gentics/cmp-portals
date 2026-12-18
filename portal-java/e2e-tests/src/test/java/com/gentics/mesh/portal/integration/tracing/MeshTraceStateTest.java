package com.gentics.mesh.portal.integration.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.Before;
import org.junit.Test;
import org.mockserver.model.HttpRequest;

import com.gentics.mesh.portal.PortalTestSetting;
import com.gentics.mesh.portal.TestData;
import com.gentics.mesh.portal.tests.AbstractEndToEndTest;
import com.gentics.mesh.portal.tracing.RequestTracing;

/**
 * Test cases for the trace context, which the portal sends to Mesh, when it runs with the OpenTelemetry Java agent and the
 * sampler of the portal extension. Requests, which are not traced, are marked in the trace state (<code>gentics=excluded</code>),
 * so that Mesh does not trace them either.
 *
 * <p>
 *     Runs with the agent and the extension (execution "tracing-tests" of the surefire plugin). The requests to Mesh are
 *     recorded by the Mesh proxy.
 * </p>
 */
@PortalTestSetting(meshImage = "docker.gentics.com/gentics/mesh-hsqldb", defaultLanguage = "de", testData = TestData.REF, meshProxy = true)
public class MeshTraceStateTest extends AbstractEndToEndTest {
	/**
	 * Entry in the trace state, which marks requests excluded from tracing
	 */
	public final static String EXCLUDED_ENTRY = "gentics=excluded";

	@Before
	public void setup() {
		portal.forwardToMesh();
	}

	/**
	 * Test that the GraphQL requests to Mesh, which are sent for a request of the Blackbox exporter, are not sampled and carry the marker
	 */
	@Test
	public void testBlackboxRequestMarked() {
		RawHttp.Response response = RawHttp.get(portal.portalPort(), RequestTracingTest.CONTENT_PAGE, "User-Agent", "Blackbox Exporter/cmp");
		assertThat(response.status()).as("Response status").isEqualTo(200);
		assertThat(response.header(RequestTracing.TRACE_ID_HEADER)).as("Trace ID header").isNull();

		assertThat(graphQlRequests()).as("GraphQL requests to Mesh").isNotEmpty().allSatisfy(request -> {
			assertThat(sampled(request)).as("Sampled flag of the traceparent " + request.getFirstHeader("traceparent")).isFalse();
			assertThat(traceStateEntries(request)).as("Trace state entries").contains(EXCLUDED_ENTRY);
		});
	}

	/**
	 * Test that the GraphQL requests to Mesh, which are sent for a traced request, are sampled, belong to the request's trace and
	 * carry no marker
	 */
	@Test
	public void testTracedRequestNotMarked() {
		RawHttp.Response response = RawHttp.get(portal.portalPort(), RequestTracingTest.CONTENT_PAGE + "?test=not-marked");
		assertThat(response.status()).as("Response status").isEqualTo(200);
		String traceId = response.header(RequestTracing.TRACE_ID_HEADER);
		assertThat(traceId).as("Trace ID header").isNotNull();

		assertThat(graphQlRequests()).as("GraphQL requests to Mesh").isNotEmpty().allSatisfy(request -> {
			assertThat(request.getFirstHeader("traceparent")).as("Trace ID of the traceparent").startsWith("00-" + traceId + "-");
			assertThat(sampled(request)).as("Sampled flag of the traceparent " + request.getFirstHeader("traceparent")).isTrue();
			assertThat(traceStateEntries(request)).as("Trace state entries").doesNotContain(EXCLUDED_ENTRY);
		});
	}

	/**
	 * Get the GraphQL requests, which the Mesh proxy recorded
	 * @return list of requests
	 */
	protected List<HttpRequest> graphQlRequests() {
		return Arrays.stream(portal.meshProxy().retrieveRecordedRequests(HttpRequest.request()))
			.filter(request -> request.getPath().getValue().endsWith("/graphql"))
			.collect(Collectors.toList());
	}

	/**
	 * Check whether the sampled flag of the request's traceparent header is set
	 * @param request request
	 * @return true when sampled
	 */
	protected boolean sampled(HttpRequest request) {
		String traceparent = request.getFirstHeader("traceparent");
		assertThat(traceparent).as("traceparent").matches("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
		return (Integer.parseInt(traceparent.substring(53), 16) & 1) == 1;
	}

	/**
	 * Get the entries of the request's tracestate header
	 * @param request request
	 * @return list of entries (empty without header)
	 */
	protected List<String> traceStateEntries(HttpRequest request) {
		return Arrays.stream(request.getFirstHeader("tracestate").split(","))
			.map(String::trim)
			.filter(entry -> !entry.isEmpty())
			.collect(Collectors.toList());
	}
}
