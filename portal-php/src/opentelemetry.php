<?php

/*
 * Register the hooks of the OpenTelemetry instrumentation,
 * see \Gentics\PortalPhp\Features\OpenTelemetry\Instrumentation.
 * Loaded via composer "autoload.files", so the hooks exist before Kernel::handle runs. The service provider is only
 * registered inside Kernel::handle, and the extension does not apply a hook to a call that is already running.
 */
\Gentics\PortalPhp\Features\OpenTelemetry\Instrumentation::register();
