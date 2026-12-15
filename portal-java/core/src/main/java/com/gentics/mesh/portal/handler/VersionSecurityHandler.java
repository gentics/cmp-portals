package com.gentics.mesh.portal.handler;

import com.gentics.mesh.core.rest.common.PermissionInfo;
import com.gentics.mesh.portal.config.PortalConfig;
import com.gentics.mesh.portal.config.option.MeshOptions;
import com.gentics.mesh.portal.util.RxUtils;
import com.gentics.mesh.rest.client.MeshRestClient;
import com.gentics.mesh.rest.client.MeshRestClientConfig;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpHeaders;
import io.vertx.ext.web.RoutingContext;
import okhttp3.OkHttpClient;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Handler that protects the version endpoint.
 *
 * <p>
 *     The request must contain an {@code Authorization} header of the form
 *     {@code Bearer <token>}, where the token is a Mesh API key. The token is
 *     used to load the configured {@link PortalConfig#getMeshProject() Mesh project},
 *     and the request is only allowed when the respective user has
 *     <em>update</em> permission on that project.
 * </p>
 *
 * <ul>
 *     <li>Missing or malformed {@code Authorization} header: <em>403 Forbidden</em></li>
 *     <li>Mesh request fails, or no update permission: <em>401 Unauthorized</em></li>
 * </ul>
 */
@Singleton
public class VersionSecurityHandler implements Handler<RoutingContext> {

	private static final Logger log = LoggerFactory.getLogger(VersionSecurityHandler.class);

	private static final String BEARER = "bearer";

	private final PortalConfig config;
	private final OkHttpClient okClient;

	@Inject
	public VersionSecurityHandler(PortalConfig config, OkHttpClient okClient) {
		this.config = config;
		this.okClient = okClient;
	}

	@Override
	public void handle(RoutingContext rc) {
		String token = extractBearerToken(rc.request().getHeader(HttpHeaders.AUTHORIZATION));

		if (token == null) {
			log.warn("Forbidden request to {}: missing or invalid authorization header", rc.normalizedPath());
			end(rc, HttpResponseStatus.FORBIDDEN);
			return;
		}

		MeshRestClient client;

		try {
			client = createClient(token);
		} catch (Exception e) {
			log.warn("Could not create Mesh client to check permissions: {}", e.getMessage(), e);
			end(rc, HttpResponseStatus.UNAUTHORIZED);
			return;
		}

		client.findProjectByName(config.getMeshProject())
			.toSingle()
			.observeOn(RxUtils.scheduler(rc))
			.doFinally(client::close)
			.subscribe(
				project -> {
					PermissionInfo perms = project.getPermissions();

					if (perms != null && Boolean.TRUE.equals(perms.getUpdate())) {
						log.trace("Request to {} allowed", rc.normalizedPath());
						rc.next();
					} else {
						log.warn("Unauthorized request to {}: missing update permission on project", rc.normalizedPath());
						end(rc, HttpResponseStatus.UNAUTHORIZED);
					}
				},
				error -> {
					log.warn("Unauthorized request to {}: {}", rc.normalizedPath(), error.getMessage());
					end(rc, HttpResponseStatus.UNAUTHORIZED);
				});
	}

	/**
	 * Extract the token from a {@code Bearer <token>} authorization header.
	 *
	 * @param header The authorization header value
	 * @return The token, or {@code null} if the header is missing or malformed
	 */
	private String extractBearerToken(String header) {
		if (StringUtils.isEmpty(header)) {
			return null;
		}

		String[] parts = header.split(" ");

		if (parts.length != 2 || !BEARER.equalsIgnoreCase(parts[0]) || parts[1].isEmpty()) {
			return null;
		}

		return parts[1];
	}

	/**
	 * Create a new Mesh client which uses the given token as API key.
	 *
	 * <p>
	 *     A dedicated client is created so the shared admin client is not
	 *     modified.
	 * </p>
	 *
	 * @param token The Mesh API key
	 * @return A new Mesh client authenticated with the given token
	 */
	private MeshRestClient createClient(String token) {
		MeshOptions meshOptions = config.getMeshOptions();
		MeshRestClientConfig clientConfig = MeshRestClientConfig.newConfig()
			.setHost(meshOptions.getHost())
			.setPort(meshOptions.getPort())
			.setSsl(meshOptions.isSsl())
			.setProtocolVersion(meshOptions.getProtocolVersion())
			.build();

		return MeshRestClient.create(clientConfig, okClient).setAPIKey(token);
	}

	private void end(RoutingContext rc, HttpResponseStatus status) {
		if (!rc.response().ended()) {
			rc.response().setStatusCode(status.code()).end();
		}
	}
}
