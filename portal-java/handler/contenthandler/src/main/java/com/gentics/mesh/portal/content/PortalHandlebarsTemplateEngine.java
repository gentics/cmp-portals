package com.gentics.mesh.portal.content;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Map;

import com.github.jknack.handlebars.io.TemplateLoader;
import com.github.jknack.handlebars.io.TemplateSource;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.templ.handlebars.impl.HandlebarsTemplateEngineImpl;

/**
 * Handlebars template engine which resolves partials relative to the directory of the template
 * that is currently being rendered, also when the template is taken from the template cache.
 *
 * <p>
 * The {@link HandlebarsTemplateEngineImpl} of Vert.x uses a single template loader with a mutable
 * prefix (the directory of the rendered template). The prefix is only set when a template is
 * compiled, but partials are loaded by Handlebars when the template is <em>applied</em>. So when a
 * template is taken from the cache, its partials are resolved relative to the directory of the
 * template which was compiled last, which might be a completely different directory. Also, since
 * applying the template happens outside the synchronized block, concurrent renderings of templates
 * from different directories can interfere with each other, even without the cache.
 * </p>
 *
 * <p>
 * This engine replaces the template loader of the Handlebars instance with a loader that uses the
 * template directory of the current thread, which is set for the duration of
 * {@link #render(Map, String)}. This relies on the fact that {@link HandlebarsTemplateEngineImpl#render(Map, String)}
 * compiles and applies the template synchronously in the calling thread.
 * </p>
 */
public class PortalHandlebarsTemplateEngine extends HandlebarsTemplateEngineImpl {

	/**
	 * Directory of the template that is currently rendered by this thread.
	 */
	private final ThreadLocal<String> currentDirectory = new ThreadLocal<>();

	/**
	 * Directory of the template that was rendered last. Only used as fallback, when the loader is
	 * used outside of {@link #render(Map, String)} (this is how the original loader behaves).
	 */
	private volatile String lastDirectory = "";

	private final Vertx vertx;

	/**
	 * Create an instance.
	 * @param vertx Vert.x instance
	 * @param extension template file extension
	 */
	public PortalHandlebarsTemplateEngine(Vertx vertx, String extension) {
		super(vertx, extension);
		this.vertx = vertx;
		unwrap().with(new DirectoryAwareLoader(unwrap().getLoader().getCharset()));
	}

	@Override
	public Future<Buffer> render(Map<String, Object> context, String templateFile) {
		String directory = directoryOf(adjustLocation(templateFile));
		String previous = currentDirectory.get();

		currentDirectory.set(directory);
		lastDirectory = directory;

		try {
			return super.render(context, templateFile);
		} finally {
			// Restore the previous directory, in case a template is rendered from within a helper.
			if (previous == null) {
				currentDirectory.remove();
			} else {
				currentDirectory.set(previous);
			}
		}
	}

	/**
	 * Get the directory part of the given template path (same logic as in {@link HandlebarsTemplateEngineImpl}).
	 * @param src template path
	 * @return directory, or an empty string if the path does not contain a directory
	 */
	private static String directoryOf(String src) {
		int idx = src.lastIndexOf('/');
		if (java.io.File.separatorChar == '\\') {
			idx = Math.max(idx, src.lastIndexOf('\\'));
		}
		return idx == -1 ? "" : src.substring(0, idx);
	}

	/**
	 * Template loader which resolves locations relative to the directory of the template, which is
	 * currently rendered by the calling thread.
	 */
	private class DirectoryAwareLoader implements TemplateLoader {
		private Charset charset;

		DirectoryAwareLoader(Charset charset) {
			this.charset = charset != null ? charset : Charset.defaultCharset();
		}

		@Override
		public TemplateSource sourceAt(String location) throws IOException {
			String loc = resolve(location);

			if (!vertx.fileSystem().existsBlocking(loc)) {
				throw new FileNotFoundException(loc);
			}

			Buffer templ = vertx.fileSystem().readFileBlocking(loc);

			if (templ == null) {
				throw new IOException("Cannot read resource " + loc);
			}

			long lastMod = System.currentTimeMillis();

			return new TemplateSource() {
				@Override
				public String content(Charset charset) {
					return templ.toString(charset);
				}

				@Override
				public String filename() {
					return loc;
				}

				@Override
				public long lastModified() {
					return lastMod;
				}
			};
		}

		@Override
		public String resolve(String location) {
			return getPrefix() + "/" + adjustLocation(location);
		}

		@Override
		public String getPrefix() {
			String directory = currentDirectory.get();
			return directory != null ? directory : lastDirectory;
		}

		@Override
		public String getSuffix() {
			return extension;
		}

		@Override
		public void setPrefix(String prefix) {
			// The prefix is determined by the template being rendered
		}

		@Override
		public void setSuffix(String suffix) {
			extension = suffix;
		}

		@Override
		public void setCharset(Charset charset) {
			this.charset = charset;
		}

		@Override
		public Charset getCharset() {
			return charset;
		}
	}
}
