package com.gentics.mesh.portal.content;

import io.vertx.core.Vertx;
import io.vertx.ext.web.templ.handlebars.HandlebarsTemplateEngine;

/**
 * Test rendering templates from different directories with the {@link PortalHandlebarsTemplateEngine}.
 */
public class PortalHandlebarsTemplateEngineSubdirectoryTest extends AbstractTemplateEngineSubdirectoryTest {
	@Override
	protected HandlebarsTemplateEngine createEngine(Vertx vertx) {
		return new PortalHandlebarsTemplateEngine(vertx, ".hbs");
	}
}
