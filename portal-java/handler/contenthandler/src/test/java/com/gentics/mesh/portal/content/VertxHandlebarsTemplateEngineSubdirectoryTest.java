package com.gentics.mesh.portal.content;

import org.junit.Ignore;

import io.vertx.core.Vertx;
import io.vertx.ext.web.templ.handlebars.HandlebarsTemplateEngine;
import io.vertx.ext.web.templ.handlebars.impl.HandlebarsTemplateEngineImpl;

/**
 * Reproduces the problem with partials of cached templates in the original {@link HandlebarsTemplateEngineImpl}
 * of Vert.x. The test is ignored, because it fails until the problem is fixed in Vert.x.
 * See {@link PortalHandlebarsTemplateEngine} for details.
 */
@Ignore("Reproduces the bug in HandlebarsTemplateEngineImpl of Vert.x, which is worked around by PortalHandlebarsTemplateEngine")
public class VertxHandlebarsTemplateEngineSubdirectoryTest extends AbstractTemplateEngineSubdirectoryTest {
	@Override
	protected HandlebarsTemplateEngine createEngine(Vertx vertx) {
		return new HandlebarsTemplateEngineImpl(vertx, ".hbs");
	}
}
