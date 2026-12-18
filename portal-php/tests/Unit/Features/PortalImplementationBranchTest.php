<?php

namespace Gentics\PortalPhp\Tests\Unit\Features;

use Gentics\Mesh\Client\MeshClient;
use Gentics\Mesh\Client\Rest\MeshRequest;
use Gentics\PortalPhp\Features\Mesh\GraphqlLoader;
use Gentics\PortalPhp\Features\PortalImplementation\BranchImplementation;
use Gentics\PortalPhp\Features\PortalImplementation\PortalImplementationService;
use Gentics\PortalPhp\PortalPhp;
use Gentics\PortalPhp\Tests\TestCase;
use GuzzleHttp\Psr7\Response as GuzzleResponse;
use Illuminate\Filesystem\Filesystem;
use PHPUnit\Framework\MockObject\MockObject;
use Psr\Http\Message\RequestInterface;
use Symfony\Component\HttpKernel\Exception\NotFoundHttpException;
use ZipArchive;

/**
 * Test cases for using the portal implementation of a CMS branch, which the CMS publishes as additional node with the
 * global ID of the CMS branch in the field "branch".
 */
class PortalImplementationBranchTest extends TestCase
{
    /** Global ID of the CMS branch */
    protected const CMS_BRANCH = 'A547.1';


    /**
     * @var string
     */
    protected $baseDir;

    /**
     * @var MeshClient|MockObject
     */
    protected $meshClient;

    /**
     * @var PortalImplementationService
     */
    protected $service;

    /**
     * @var array Implementation nodes returned by the GraphQL query (by global ID of the CMS branch, '' for the
     *      default portal implementation)
     */
    protected $nodes = [];

    /**
     * @var array Implementation GraphQL requests sent to Mesh (project, body, parameters)
     */
    protected $implementationRequests = [];

    /**
     * @var array Other GraphQL requests sent to Mesh (project, body, parameters)
     */
    protected $contentRequests = [];

    /**
     * @var array Download requests sent to Mesh (path, query)
     */
    protected $downloads = [];

    /**
     * @var string Content of the package
     */
    protected $package;

    protected function getEnvironmentSetUp($app)
    {
        parent::getEnvironmentSetUp($app);

        $app['config']->set('portal.portalImplementation', 'my-impl');
        $app['config']->set('portal.projectName', 'test');
    }

    protected function setUp(): void
    {
        parent::setUp();

        $this->baseDir = sys_get_temp_dir() . '/portal-implementation-branch-' . bin2hex(random_bytes(8));
        $this->app->usePublicPath($this->baseDir . '/public');

        /** @var PortalPhp $portalPhp */
        $portalPhp = $this->createPortalPhpWithMockedMeshClient();
        $this->meshClient = $portalPhp->getAdminMeshClient();

        $this->meshClient->method('graphQL')->willReturnCallback(function ($project, $body, $parameters) {
            if (strpos($body['query'] ?? '', 'portalphp_implementation') !== false) {
                $this->implementationRequests[] = [$project, $body, $parameters];
                $data = ['data' => ['rootNode' => ['children' => ['elements' => array_values($this->nodes)]]]];

                return $this->createMockedMeshRequest(json_encode($data));
            }

            $this->contentRequests[] = [$project, $body, $parameters];

            return $this->createMockedMeshRequest($this->loadResponseFile('/testLoadByPath.json'));
        });

        $this->meshClient->method('findNodeByUuid')->willReturnCallback(function ($project, $uuid) {
            $url = 'http://mesh:8080/api/v1/' . $project . '/nodes/' . $uuid;
            return new MeshRequest($this->meshClient, 'GET', $url, [], null);
        });

        $this->meshClient->method('send')->willReturnCallback(function (RequestInterface $request, array $options) {
            $this->downloads[] = [$request->getUri()->getPath(), $options['query']];
            file_put_contents($options['sink'], $this->package);

            return new GuzzleResponse(200);
        });

        $this->service = new PortalImplementationService(
            $portalPhp,
            [
                'views' => $this->baseDir . '/views',
                'graphql' => $this->baseDir . '/graphql',
                'lang' => $this->baseDir . '/lang',
                'static' => $this->baseDir . '/public/static',
            ],
            $this->baseDir . '/state'
        );
        $this->app->instance(PortalImplementationService::class, $this->service);

        // default portal implementation and the portal implementation of another CMS branch
        $this->nodes[''] = $this->node('uuid0', '', 'default');
        $this->nodes['A547.2'] = $this->node('uuid2', 'A547.2', 'other');
    }

    protected function tearDown(): void
    {
        (new Filesystem())->deleteDirectory($this->baseDir);

        parent::tearDown();
    }

    /**
     * Test that the portal implementation of the CMS branch is loaded into the folders of the CMS branch.
     */
    public function testSyncBranch()
    {
        $this->setPackage('checksum1', ['views/page.blade.php' => 'branch view', 'static/a.css' => 'branch css']);

        $paths = $this->service->syncBranch(self::CMS_BRANCH);

        $branchDir = $this->baseDir . '/state/branches/' . self::CMS_BRANCH;
        $this->assertEquals($branchDir . '/views', $paths['views']);
        $this->assertEquals($branchDir . '/static', $paths['static']);
        $this->assertEquals('branch view', file_get_contents($branchDir . '/views/page.blade.php'));
        $this->assertEquals('branch css', file_get_contents($branchDir . '/static/a.css'));
        $this->assertFileDoesNotExist($this->baseDir . '/views/page.blade.php', 'Default views must not be changed');

        $this->assertCount(1, $this->implementationRequests);
        $this->assertEquals(['version' => 'published'], $this->implementationRequests[0][2]);
        $this->assertEquals([[
            '/api/v1/test/nodes/uuid1/binary/package',
            ['version' => 'published', 'lang' => 'en'],
        ]], $this->downloads);

        // without force, the CMS branch is not loaded again
        $this->assertEquals($paths, $this->service->syncBranch(self::CMS_BRANCH, false));
        $this->assertCount(1, $this->implementationRequests);

        // with force, it is checked again, but only downloaded when changed
        $this->assertEquals($paths, $this->service->syncBranch(self::CMS_BRANCH, true));
        $this->assertCount(2, $this->implementationRequests);
        $this->assertCount(1, $this->downloads);

        $this->setPackage('checksum2', ['views/page.blade.php' => 'changed view']);
        $this->service->syncBranch(self::CMS_BRANCH, true);
        $this->assertCount(2, $this->downloads);
        $this->assertEquals('changed view', file_get_contents($branchDir . '/views/page.blade.php'));
    }

    /**
     * Test that a CMS branch without portal implementation uses the default portal implementation, and is only
     * checked again with force.
     */
    public function testSyncBranchNotFound()
    {
        $this->assertNull($this->service->syncBranch(self::CMS_BRANCH));
        $this->assertNull($this->service->syncBranch(self::CMS_BRANCH, false));
        $this->assertCount(1, $this->implementationRequests);
        $this->assertEmpty($this->downloads);

        $this->assertNull($this->service->syncBranch(self::CMS_BRANCH, true));
        $this->assertCount(2, $this->implementationRequests);
    }

    /**
     * Test that invalid global IDs are rejected without asking Mesh.
     */
    public function testSyncBranchInvalid()
    {
        $this->nodes['..'] = $this->node('uuid3', '..', 'invalid');

        $invalidBranches = [
            '..',
            '../' . self::CMS_BRANCH,
            self::CMS_BRANCH . '/x',
            '.hidden',
            '',
            self::CMS_BRANCH . "\n",
        ];
        foreach ($invalidBranches as $invalid) {
            $this->assertNull($this->service->syncBranch($invalid), 'Paths for ' . json_encode($invalid));
        }

        $this->assertEmpty($this->implementationRequests);
        $this->assertDirectoryDoesNotExist($this->baseDir . '/state/branches');
    }

    /**
     * Test that the default portal implementation is the one with an empty field "branch".
     */
    public function testSyncDefault()
    {
        $this->setPackage('checksum1', ['views/page.blade.php' => 'branch view']);
        unset($this->nodes['']);

        $this->assertEquals(PortalImplementationService::STATUS_NOT_FOUND, $this->service->sync());
        $this->assertEmpty($this->downloads);

        $this->nodes[''] = $this->node('uuid0', '', 'default');
        $this->assertEquals(PortalImplementationService::STATUS_UPDATED, $this->service->sync());
        $this->assertEquals('/api/v1/test/nodes/uuid0/binary/package', $this->downloads[0][0]);
    }

    /**
     * Test that the views, queries and translations of the branch are used, falling back to the default ones.
     */
    public function testUseBranch()
    {
        $this->write('views/branchtest.blade.php', 'default view');
        $this->write('views/onlydefault.blade.php', 'default only');
        $this->write('graphql/onlydefault.graphql', '{ default }');
        $this->write('lang/en/messages.php', '<?php return ["greeting" => "Hello", "other" => "Other"];');
        $this->app['view']->getFinder()->prependLocation($this->baseDir . '/views');
        $this->app['translator']->getLoader()->addPath($this->baseDir . '/lang');

        $this->setPackage('checksum1', [
            'views/branchtest.blade.php' => 'branch view',
            'graphql/loadContent.graphql' => '{ branch }',
            'lang/en/messages.php' => '<?php return ["greeting" => "Hello branch"];',
        ]);

        $branchImplementation = $this->app->make(BranchImplementation::class);
        $this->assertTrue($branchImplementation->useBranch(self::CMS_BRANCH, true));

        $this->assertEquals('branch view', view('branchtest')->render());
        $this->assertEquals('default only', view('onlydefault')->render());
        $this->assertEquals('Hello branch', __('messages.greeting'));
        $this->assertEquals('Other', __('messages.other'));

        $branchDir = $this->baseDir . '/state/branches/' . self::CMS_BRANCH;
        $this->assertEquals(
            realpath($branchDir . '/graphql/loadContent.graphql'),
            $branchImplementation->resolve('graphql', 'loadContent.graphql')
        );
        $this->assertNull($branchImplementation->resolve('graphql', 'onlydefault.graphql'));
        $this->assertNull(
            $branchImplementation->resolve('graphql', '../views/branchtest.blade.php'),
            'File outside the folder'
        );
        $this->assertStringContainsString('{ branch }', (new GraphqlLoader('loadContent'))->useCache(false)->build());
    }

    /**
     * Test that the preview with the parameter cmsBranch renders the view of the portal implementation of the CMS
     * branch, and loads the content as without the parameter.
     */
    public function testPreview()
    {
        $this->setPackage('checksum1', ['views/branchtest.blade.php' => 'branch preview']);

        $response = $this->postJson('/api/preview/page.html?cmsBranch=' . self::CMS_BRANCH, [
            'fields' => ['templateName' => 'branchtest'],
        ]);

        $response->assertOk();
        $this->assertEquals('branch preview', $response->getContent());
        $this->assertNotEmpty($this->contentRequests);
        $this->assertNull($this->contentRequests[0][2]['branch'] ?? null);
    }

    /**
     * Test that the preview with the parameter cmsBranch for a CMS branch without portal implementation uses the
     * default portal implementation.
     */
    public function testPreviewWithoutBranchImplementation()
    {
        $this->write('views/branchtest.blade.php', 'default preview');
        $this->app['view']->getFinder()->prependLocation($this->baseDir . '/views');

        $response = $this->postJson('/api/preview/page.html?cmsBranch=unknown', [
            'fields' => ['templateName' => 'branchtest'],
        ]);

        $response->assertOk();
        $this->assertEquals('default preview', $response->getContent());
        $this->assertNotEmpty($this->contentRequests);
        $this->assertNull($this->contentRequests[0][2]['branch'] ?? null);
        $this->assertCount(1, $this->implementationRequests);
        $this->assertEmpty($this->downloads);
    }

    /**
     * Test that the static files of the portal implementation of the CMS branch are served, falling back to the files
     * of public/static.
     */
    public function testStaticFiles()
    {
        $this->write('public/static/onlydefault.css', 'default only');
        $this->write('public/static/a.css', 'default css');
        $this->setPackage('checksum1', ['static/a.css' => 'branch css']);

        $response = $this->get('/static/a.css?cmsBranch=' . self::CMS_BRANCH);
        $response->assertOk();
        $this->assertEquals('branch css', file_get_contents($response->baseResponse->getFile()->getPathname()));

        $response = $this->get('/static/onlydefault.css?cmsBranch=' . self::CMS_BRANCH);
        $response->assertOk();
        $this->assertEquals('default only', file_get_contents($response->baseResponse->getFile()->getPathname()));

        foreach (['unknown', '..', '../' . self::CMS_BRANCH] as $other) {
            $response = $this->get('/static/a.css?cmsBranch=' . urlencode($other));
            $response->assertOk();
            $this->assertEquals(
                'default css',
                file_get_contents($response->baseResponse->getFile()->getPathname()),
                'File for CMS branch ' . $other
            );
        }

        $response = $this->get('/static/a.css?cmsBranch[]=' . self::CMS_BRANCH);
        $response->assertOk();
        $this->assertEquals('default css', file_get_contents($response->baseResponse->getFile()->getPathname()));

        // The portal renders its error page for 404 errors, so check the exception
        $this->withoutExceptionHandling();
        $this->assertNotFound('/static/missing.css?cmsBranch=' . self::CMS_BRANCH);
        $this->assertNotFound('/static/../../../../../etc/passwd?cmsBranch=' . self::CMS_BRANCH);
        $this->assertNotFound('/static/%2e%2e/%2e%2e/%2e%2e/%2e%2e/etc/passwd?cmsBranch=' . self::CMS_BRANCH);
    }

    /**
     * Test that the static files of the portal implementation of the CMS branch and of public/static are served with
     * the content type of their file extension (like the web server does), not with the type guessed from the content.
     */
    public function testStaticFilesContentType()
    {
        $this->write('public/static/onlydefault.css', 'body { color: blue; }');
        $this->setPackage('checksum1', [
            'static/a.css' => 'body { color: red; }',
            'static/a.js' => 'console.log("branch");',
            'static/a.svg' => '<svg xmlns="http://www.w3.org/2000/svg"></svg>',
        ]);

        $expected = [
            '/static/a.css' => 'text/css',
            '/static/a.js' => 'text/javascript',
            '/static/a.svg' => 'image/svg+xml',
            '/static/onlydefault.css' => 'text/css',
        ];

        foreach ($expected as $path => $contentType) {
            $response = $this->get($path . '?cmsBranch=' . self::CMS_BRANCH);
            $response->assertOk();
            $this->assertEquals(
                $contentType,
                trim(explode(';', $response->headers->get('Content-Type'))[0]),
                'Content type of ' . $path
            );
        }
    }

    /**
     * Test that the static files of public/static are served with the content type of their file extension, when the
     * CMS branch has no portal implementation (it did not change the portal implementation).
     */
    public function testStaticFilesContentTypeWithoutBranchImplementation()
    {
        $this->write('public/static/a.css', 'body { color: blue; }');
        $this->write('public/static/a.js', 'console.log("default");');

        foreach (['/static/a.css' => 'text/css', '/static/a.js' => 'text/javascript'] as $path => $contentType) {
            $response = $this->get($path . '?cmsBranch=' . self::CMS_BRANCH);
            $response->assertOk();
            $this->assertEquals(
                $contentType,
                trim(explode(';', $response->headers->get('Content-Type'))[0]),
                'Content type of ' . $path
            );
        }
    }

    /**
     * Assert that the request fails with 404.
     *
     * @param string $uri
     */
    protected function assertNotFound(string $uri)
    {
        try {
            $this->get($uri);
            $this->fail('Expected 404 for ' . $uri);
        } catch (NotFoundHttpException $e) {
            $this->assertEquals(404, $e->getStatusCode(), $uri);
        }
    }

    /**
     * Set the implementation node of {@see CMS_BRANCH} returned by the GraphQL query and the content of the package,
     * which is returned for all downloads.
     *
     * @param string $checksum
     * @param array $entries Map of entry names to contents
     */
    protected function setPackage(string $checksum, array $entries)
    {
        $this->nodes[self::CMS_BRANCH] = $this->node('uuid1', self::CMS_BRANCH, $checksum);

        $file = tempnam(sys_get_temp_dir(), 'portal-implementation-package-');
        $zip = new ZipArchive();
        $zip->open($file, ZipArchive::OVERWRITE);

        foreach ($entries as $name => $content) {
            $zip->addFromString($name, $content);
        }

        $zip->close();
        $this->package = file_get_contents($file);
        unlink($file);
    }

    /**
     * Create an implementation node as returned by the GraphQL query.
     *
     * @param string $uuid
     * @param string $cmsBranch Global ID of the CMS branch, empty for the default portal implementation
     * @param string $checksum
     * @return array
     */
    protected function node(string $uuid, string $cmsBranch, string $checksum): array
    {
        return [
            'uuid' => $uuid,
            'language' => 'en',
            'fields' => [
                'branch' => $cmsBranch,
                'package' => ['binaryUuid' => 'binary' . $uuid, 'fileName' => 'impl.zip', 'sha512sum' => $checksum],
            ],
        ];
    }

    /**
     * @param string $path
     * @param string $content
     */
    protected function write(string $path, string $content)
    {
        $file = $this->baseDir . '/' . $path;
        (new Filesystem())->ensureDirectoryExists(dirname($file));
        file_put_contents($file, $content);
    }
}
