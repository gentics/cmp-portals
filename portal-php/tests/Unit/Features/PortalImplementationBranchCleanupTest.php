<?php

namespace Gentics\PortalPhp\Tests\Unit\Features;

use Gentics\PortalPhp\Features\PortalImplementation\PortalImplementationService;
use Gentics\PortalPhp\PortalPhp;
use Gentics\PortalPhp\Tests\TestCase;
use Illuminate\Filesystem\Filesystem;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\Log;

/**
 * Test cases for deleting the folders of CMS branches, which have no portal implementation in Mesh anymore.
 */
class PortalImplementationBranchCleanupTest extends TestCase
{
    protected const EXISTING = 'A547.1';

    protected const REMOVED = 'A547.2';

    /**
     * @var string
     */
    protected $baseDir;

    /**
     * @var string Folder containing the folders of the CMS branches
     */
    protected $branchesDir;

    /**
     * @var PortalImplementationService
     */
    protected $service;

    /**
     * @var array Implementation nodes returned by the GraphQL query
     */
    protected $nodes = [];

    /**
     * @var array|null Errors returned by the GraphQL query
     */
    protected $errors = null;

    protected function getEnvironmentSetUp($app)
    {
        parent::getEnvironmentSetUp($app);

        $app['config']->set('portal.portalImplementation', 'my-impl');
        $app['config']->set('portal.projectName', 'test');
    }

    protected function setUp(): void
    {
        parent::setUp();

        $this->baseDir = sys_get_temp_dir() . '/portal-implementation-cleanup-' . bin2hex(random_bytes(8));
        $this->branchesDir = $this->baseDir . '/state/' . PortalImplementationService::BRANCHES_DIR;

        /** @var PortalPhp $portalPhp */
        $portalPhp = $this->createPortalPhpWithMockedMeshClient();

        // There is no default portal implementation, so the command succeeds without downloading anything
        $portalPhp->getAdminMeshClient()->method('graphQL')->willReturnCallback(function () {
            $data = $this->errors !== null
                ? ['errors' => $this->errors]
                : ['data' => ['rootNode' => ['children' => ['elements' => $this->nodes]]]];

            return $this->createMockedMeshRequest(json_encode($data));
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

        $this->createBranchFolder(self::EXISTING);
        $this->createBranchFolder(self::REMOVED);
    }

    protected function tearDown(): void
    {
        (new Filesystem())->deleteDirectory($this->baseDir);

        parent::tearDown();
    }

    /**
     * Test that only the folders of CMS branches without portal implementation are deleted, and that other folders and
     * files are kept.
     */
    public function testDeleteFoldersOfRemovedBranches()
    {
        mkdir($this->branchesDir . '/.hidden');
        file_put_contents($this->branchesDir . '/file.txt', 'content');
        $this->nodes = [$this->node('uuid0', ''), $this->node('uuid1', self::EXISTING)];

        $this->assertEquals([self::REMOVED], $this->service->cleanupBranches());

        $this->assertFileExists($this->branchesDir . '/' . self::EXISTING . '/views/page.blade.php');
        $this->assertDirectoryDoesNotExist($this->branchesDir . '/' . self::REMOVED);
        $this->assertDirectoryExists($this->branchesDir . '/.hidden');
        $this->assertFileExists($this->branchesDir . '/file.txt');
    }

    /**
     * Test that all folders of CMS branches are deleted, when there are no portal implementations of CMS branches.
     */
    public function testDeleteAllWithoutBranchImplementations()
    {
        $this->nodes = [$this->node('uuid0', '')];

        $deleted = $this->service->cleanupBranches();
        sort($deleted);

        $this->assertEquals([self::EXISTING, self::REMOVED], $deleted);
        $this->assertDirectoryDoesNotExist($this->branchesDir . '/' . self::EXISTING);
        $this->assertDirectoryDoesNotExist($this->branchesDir . '/' . self::REMOVED);
    }

    /**
     * Test that nothing is deleted, when the portal implementations can not be loaded.
     */
    public function testNothingDeletedOnError()
    {
        $this->errors = [['message' => 'Mesh error']];

        try {
            $this->service->cleanupBranches();
            $this->fail('Expected an exception');
        } catch (\Throwable $e) {
            $this->assertStringContainsString('Mesh error', $e->getMessage());
        }

        $this->assertDirectoryExists($this->branchesDir . '/' . self::EXISTING);
        $this->assertDirectoryExists($this->branchesDir . '/' . self::REMOVED);
    }

    /**
     * Test that the command deletes the folders of CMS branches without portal implementation.
     */
    public function testCommand()
    {
        $this->nodes = [$this->node('uuid1', self::EXISTING)];

        $this->assertEquals(0, Artisan::call('portal:implementation:sync'));

        $this->assertDirectoryExists($this->branchesDir . '/' . self::EXISTING);
        $this->assertDirectoryDoesNotExist($this->branchesDir . '/' . self::REMOVED);
    }

    /**
     * Test that the command logs an error, but succeeds, when the cleanup fails after the default portal
     * implementation was synchronized.
     */
    public function testCommandError()
    {
        $service = $this->getMockBuilder(PortalImplementationService::class)
            ->disableOriginalConstructor()
            ->onlyMethods(['isEnabled', 'getKeyword', 'sync', 'cleanupBranches'])
            ->getMock();
        $service->method('isEnabled')->willReturn(true);
        $service->method('getKeyword')->willReturn('my-impl');
        $service->method('sync')->willReturn(PortalImplementationService::STATUS_UNCHANGED);
        $service->method('cleanupBranches')->willThrowException(new \RuntimeException('Mesh unavailable'));
        $this->app->instance(PortalImplementationService::class, $service);

        Log::shouldReceive('error')->once()->withArgs(function ($message) {
            return strpos($message, 'Could not delete the portal implementations of removed CMS branches') === 0;
        });
        Log::shouldReceive('warning', 'info', 'debug');

        $this->assertEquals(0, Artisan::call('portal:implementation:sync'));
    }

    /**
     * Test that the scheduled synchronization deletes the folders of CMS branches without portal implementation.
     */
    public function testScheduled()
    {
        $this->nodes = [$this->node('uuid1', self::EXISTING)];

        $this->assertEquals(0, Artisan::call('schedule:run'));

        $this->assertDirectoryExists($this->branchesDir . '/' . self::EXISTING);
        $this->assertDirectoryDoesNotExist($this->branchesDir . '/' . self::REMOVED);
    }

    /**
     * Test that the scheduled synchronization logs an error, when the cleanup fails after the default portal
     * implementation was synchronized, without reporting the synchronization as failed.
     */
    public function testScheduledError()
    {
        $service = $this->getMockBuilder(PortalImplementationService::class)
            ->disableOriginalConstructor()
            ->onlyMethods(['isEnabled', 'getKeyword', 'sync', 'cleanupBranches'])
            ->getMock();
        $service->method('isEnabled')->willReturn(true);
        $service->method('getKeyword')->willReturn('my-impl');
        $service->expects($this->once())->method('sync')->willReturn(PortalImplementationService::STATUS_UNCHANGED);
        $service->expects($this->once())->method('cleanupBranches')
            ->willThrowException(new \RuntimeException('Mesh unavailable'));
        $this->app->instance(PortalImplementationService::class, $service);
        Log::spy();

        Artisan::call('schedule:run');

        Log::shouldHaveReceived('error')->withArgs(function ($message) {
            return str_contains($message, 'Could not delete the portal implementations of removed CMS branches')
                && str_contains($message, 'Mesh unavailable');
        })->once();
        Log::shouldNotHaveReceived('error', [\Mockery::on(function ($message) {
            return str_contains($message, 'Could not load portal implementation');
        })]);
    }

    /**
     * Create the folder of a CMS branch with a view.
     *
     * @param string $cmsBranch
     */
    protected function createBranchFolder(string $cmsBranch)
    {
        mkdir($this->branchesDir . '/' . $cmsBranch . '/views', 0777, true);
        file_put_contents($this->branchesDir . '/' . $cmsBranch . '/views/page.blade.php', 'page');
    }

    /**
     * Create an implementation node as returned by the GraphQL query.
     *
     * @param string $uuid
     * @param string $cmsBranch
     * @return array
     */
    protected function node(string $uuid, string $cmsBranch): array
    {
        return [
            'uuid' => $uuid,
            'language' => 'en',
            'fields' => [
                'branch' => $cmsBranch,
                'package' => ['binaryUuid' => 'binary' . $uuid, 'fileName' => 'impl.zip', 'sha512sum' => $uuid],
            ],
        ];
    }
}
