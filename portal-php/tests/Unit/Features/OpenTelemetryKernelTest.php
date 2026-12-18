<?php

namespace Gentics\PortalPhp\Tests\Unit\Features;

use Gentics\PortalPhp\Providers\ServiceProvider;
use Illuminate\Contracts\Http\Kernel as HttpKernel;
use Illuminate\Foundation\Application;
use Illuminate\Http\Request;
use OpenTelemetry\API\Instrumentation\Configurator;
use OpenTelemetry\API\Trace\SpanInterface;
use OpenTelemetry\API\Trace\SpanKind;
use OpenTelemetry\SDK\Metrics\MeterProvider;
use OpenTelemetry\SDK\Metrics\MetricExporter\InMemoryExporter as InMemoryMetricExporter;
use OpenTelemetry\SDK\Metrics\MetricReader\ExportingReader;
use OpenTelemetry\SDK\Metrics\TemporalityPreference;
use OpenTelemetry\SDK\Trace\SpanExporter\InMemoryExporter;
use OpenTelemetry\SDK\Trace\SpanProcessor\SimpleSpanProcessor;
use OpenTelemetry\SDK\Trace\TracerProvider;
use PHPUnit\Framework\Attributes\PreserveGlobalState;
use PHPUnit\Framework\Attributes\RequiresPhpExtension;
use PHPUnit\Framework\Attributes\RunInSeparateProcess;
use PHPUnit\Framework\TestCase;

/**
 * Tests the OpenTelemetry instrumentation on an application that is bootstrapped inside Kernel::handle,
 * as in production. Testbench bootstraps the application before the test, so the other tests can't show
 * whether the hook on Kernel::handle is registered in time.
 */
#[RequiresPhpExtension('opentelemetry')]
class OpenTelemetryKernelTest extends TestCase
{
    /**
     * The hook on Kernel::handle sets the trace ID header and records the request duration,
     * although the service providers are only registered inside Kernel::handle
     */
    #[RunInSeparateProcess]
    #[PreserveGlobalState(false)]
    public function testKernelHookWithApplicationBootstrappedInHandle()
    {
        $tracerProvider = new TracerProvider(new SimpleSpanProcessor(new InMemoryExporter()));
        $metricExporter = new InMemoryMetricExporter(temporality: TemporalityPreference::delta());
        $reader = new ExportingReader($metricExporter);
        $scope = Configurator::create()
            ->withTracerProvider($tracerProvider)
            ->withMeterProvider(MeterProvider::builder()->addReader($reader)->build())
            ->activate();

        // Not bootstrapped yet, like the application of a project in public/index.php
        $app = Application::configure(basePath: dirname(__DIR__, 3) . '/vendor/orchestra/testbench-core/laravel')
            ->withProviders([ServiceProvider::class])
            ->withRouting()
            ->withMiddleware()
            ->withExceptions()
            ->create();

        // Stands in for the Laravel instrumentation, which creates the server span before Kernel::handle
        $request = Request::create('/api/health/live');
        $serverSpan = $tracerProvider->getTracer('test')
            ->spanBuilder('GET')
            ->setSpanKind(SpanKind::KIND_SERVER)
            ->startSpan();
        $request->attributes->set(SpanInterface::class, $serverSpan);
        $spanScope = $serverSpan->activate();
        try {
            $response = $app->make(HttpKernel::class)->handle($request);
        } finally {
            $spanScope->detach();
            $serverSpan->end();
        }

        $reader->collect();
        $durations = [];
        foreach ($metricExporter->collect(true) as $metric) {
            if ($metric->name === 'http.server.request.duration') {
                $points = $metric->data->dataPoints;
                $durations = array_values(is_array($points) ? $points : iterator_to_array($points));
            }
        }
        $scope->detach();

        $this->assertSame(200, $response->getStatusCode());
        $this->assertSame($serverSpan->getContext()->getTraceId(), $response->headers->get('X-Trace-Id'));
        $this->assertCount(1, $durations);
        $this->assertSame('api/health/live', $durations[0]->attributes->get('http.route'));
    }
}
