<?php

namespace Gentics\PortalPhp\Features\PortalImplementation;

use Gentics\Mesh\Client\MeshClient;
use Gentics\PortalPhp\Features\ErrorHandler\Exceptions\PortalPhpException;
use Gentics\PortalPhp\PortalPhp;
use Illuminate\Support\Arr;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Filesystem\Filesystem;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Log;

/**
 * Loads the files of the configured portal implementation (portal.portalImplementation) from Mesh.
 *
 * The portal implementation is a published node of the schema portal.schemas.implementation, which is a direct child
 * of the root node of the configured Mesh project (default branch), and has the configured keyword in its field
 * "keyword" and an empty field "branch". Its binary field "package" contains a zip file, which is extracted by the
 * {@see PortalImplementationExtractor}. The package is only extracted again, when its checksum changed.
 *
 * The CMS publishes the portal implementation of a CMS branch as an additional node with the same keyword, which has
 * the global ID of the CMS branch in its field "branch". It is loaded by {@see syncBranch()} into a separate folder
 * per CMS branch below the folder {@see BRANCHES_DIR} of the state folder. {@see cleanupBranches()} deletes the
 * folders of CMS branches, which have no portal implementation in Mesh anymore.
 */
class PortalImplementationService
{
    public const FIELD_KEYWORD = 'keyword';
    public const FIELD_PACKAGE = 'package';
    public const FIELD_BRANCH = 'branch';

    /** Allowed global IDs of CMS branches (they are used as folder names) */
    public const CMS_BRANCH_PATTERN = '/^[0-9A-Za-z][0-9A-Za-z.-]*$/D';

    public const DEFAULT_SCHEMA = 'portalphp_implementation';

    public const STATUS_DISABLED = 'disabled';
    public const STATUS_NOT_FOUND = 'not-found';
    public const STATUS_UNCHANGED = 'unchanged';
    public const STATUS_UPDATED = 'updated';

    /** Name of the state file (in the state folder) holding the checksum of the extracted package */
    public const STATE_FILE = 'state.json';

    /** Name of the cache lock preventing concurrent synchronizations */
    public const LOCK_NAME = 'portal-implementation-sync';

    /** Name of the folder (in the state folder) containing the portal implementations of CMS branches */
    public const BRANCHES_DIR = 'branches';

    /** Maximum duration of a synchronization in seconds (for the lock) */
    public const LOCK_SECONDS = 600;

    /** Placeholder for the implementation schema name in {@see IMPLEMENTATION_QUERY} */
    protected const SCHEMA_PLACEHOLDER = '%implementationSchema%';

    /**
     * GraphQL query loading the children of the root node with the implementation schema and the given keyword (the
     * portal implementation and its versions in CMS branches).
     * The schema filter takes an enum value and the fragment a type name, so the schema name can not be a variable.
     */
    public const IMPLEMENTATION_QUERY = <<<'GRAPHQL'
query ($keyword: String) {
  rootNode {
    children(filter: {
      schema: {is: %implementationSchema%},
      fields: {%implementationSchema%: {keyword: {equals: $keyword}}}
    }) {
      elements {
        uuid
        language
        fields { ... on %implementationSchema% { branch package { binaryUuid fileName sha512sum } } }
      }
    }
  }
}
GRAPHQL;

    /**
     * @var PortalPhp
     */
    protected $portalPhp;

    /**
     * @var array Map of package folder names to the target paths
     */
    protected $targets;

    /**
     * @var string Folder for the state, the temporary files and the backups of the static folder
     */
    protected $stateDir;

    /**
     * @var PortalImplementationExtractor
     */
    protected $extractor;

    /**
     * @param PortalPhp $portalPhp
     * @param array $targets Map of package folder names to the target paths
     * @param string $stateDir Folder for the state, the temporary files and the backups of the static folder
     * @param PortalImplementationExtractor|null $extractor
     */
    public function __construct(
        PortalPhp $portalPhp,
        array $targets,
        string $stateDir,
        ?PortalImplementationExtractor $extractor = null
    ) {
        $this->portalPhp = $portalPhp;
        $this->targets = $targets;
        $this->stateDir = $stateDir;
        $this->extractor = $extractor ?? new PortalImplementationExtractor();
    }

    /**
     * Get the target paths of the package folders.
     *
     * @return array Map of package folder names to the target paths
     */
    public function getTargets(): array
    {
        return $this->targets;
    }

    /**
     * Get the configured keyword of the portal implementation.
     *
     * @return string|null
     */
    public function getKeyword(): ?string
    {
        $keyword = config('portal.portalImplementation');

        return empty($keyword) ? null : (string) $keyword;
    }

    /**
     * Check whether a portal implementation is configured.
     *
     * @return bool
     */
    public function isEnabled(): bool
    {
        return $this->getKeyword() !== null;
    }

    /**
     * Get the name of the schema of the portal implementation nodes.
     *
     * @return string
     */
    public function getSchema(): string
    {
        return config('portal.schemas.implementation') ?: self::DEFAULT_SCHEMA;
    }

    /**
     * Load the portal implementation from Mesh and extract its package, if it changed since the last
     * synchronization. Concurrent synchronizations wait for each other.
     *
     * @return string One of the STATUS_* constants
     * @throws \Throwable When the portal implementation could not be loaded or extracted, the local files are kept
     */
    public function sync(): string
    {
        if (!$this->isEnabled()) {
            return self::STATUS_DISABLED;
        }

        return Cache::lock(self::LOCK_NAME, self::LOCK_SECONDS)->block(self::LOCK_SECONDS, function () {
            return $this->doSync();
        });
    }

    /**
     * @return string
     * @throws \Throwable
     */
    protected function doSync(): string
    {
        $node = $this->select($this->findImplementations(), null);
        $status = $this->load($node, null, $this->targets, $this->stateDir);

        if ($status === self::STATUS_UPDATED) {
            $this->clearCaches();
            Log::info(sprintf('Portal implementation %s was updated', $this->getKeyword()));
        }

        return $status;
    }

    /**
     * Check whether the given string is a valid global ID of a CMS branch (see {@see CMS_BRANCH_PATTERN}).
     *
     * @param string|null $cmsBranch
     * @return bool
     */
    public static function isValidCmsBranch(?string $cmsBranch): bool
    {
        return $cmsBranch !== null && preg_match(self::CMS_BRANCH_PATTERN, $cmsBranch) === 1;
    }

    /**
     * Get the target paths of the package folders for the portal implementation of the CMS branch.
     *
     * @param string $cmsBranch Global ID of the CMS branch
     * @return array Map of package folder names to the target paths
     */
    public function getBranchTargets(string $cmsBranch): array
    {
        $dir = $this->getBranchDir($cmsBranch);
        $targets = [];

        foreach (array_keys($this->targets) as $folder) {
            $targets[$folder] = $dir . '/' . $folder;
        }

        return $targets;
    }

    /**
     * Load the portal implementation of the given CMS branch from Mesh and extract its package into the folders for
     * this CMS branch (see {@see getBranchTargets()}), if it changed since the last synchronization of the CMS branch.
     *
     * @param string $cmsBranch Global ID of the CMS branch
     * @param bool $force true to always check for changes, false to only check, when the CMS branch was not
     *      synchronized before
     * @return array|null Map of package folder names to the target paths, or null, when no portal implementation is
     *      configured, the global ID is invalid, or there is no portal implementation for the CMS branch
     * @throws \Throwable When the portal implementation could not be loaded or extracted
     */
    public function syncBranch(string $cmsBranch, bool $force = true): ?array
    {
        if (!$this->isEnabled() || !self::isValidCmsBranch($cmsBranch)) {
            return null;
        }

        $dir = $this->getBranchDir($cmsBranch);
        $targets = $this->getBranchTargets($cmsBranch);

        if ($force || empty($this->readState($dir))) {
            Cache::lock(self::LOCK_NAME . '-' . $cmsBranch, self::LOCK_SECONDS)->block(
                self::LOCK_SECONDS,
                function () use ($cmsBranch, $dir, $targets) {
                    $node = $this->select($this->findImplementations(), $cmsBranch);
                    $status = $this->load($node, $cmsBranch, $targets, $dir);

                    if ($status === self::STATUS_NOT_FOUND) {
                        $this->writeState(['status' => self::STATUS_NOT_FOUND], $dir);
                    } elseif ($status === self::STATUS_UPDATED) {
                        Log::info(sprintf(
                            'Portal implementation %s of CMS branch %s was updated',
                            $this->getKeyword(),
                            $cmsBranch
                        ));
                    }
                }
            );
        }

        return Arr::get($this->readState($dir), 'status') === self::STATUS_NOT_FOUND ? null : $targets;
    }

    /**
     * Delete the folders of CMS branches, which have no portal implementation in Mesh. Only folders, which have a
     * valid global ID as name (see {@see CMS_BRANCH_PATTERN}), are deleted. Each folder is deleted with the lock of
     * {@see syncBranch()}.
     *
     * @return array Global IDs of the CMS branches, whose folders were deleted
     * @throws \Throwable When the portal implementations could not be loaded (then nothing is deleted)
     */
    public function cleanupBranches(): array
    {
        $root = $this->stateDir . '/' . self::BRANCHES_DIR;

        if (!$this->isEnabled() || !is_dir($root)) {
            return [];
        }

        $existing = [];
        foreach ($this->findImplementations() as $node) {
            $cmsBranch = $this->branchOf($node);
            if ($cmsBranch !== '') {
                $existing[$cmsBranch] = true;
            }
        }

        $files = new Filesystem();
        $deleted = [];

        foreach ($files->directories($root) as $dir) {
            $cmsBranch = basename($dir);

            if (!self::isValidCmsBranch($cmsBranch) || isset($existing[$cmsBranch])) {
                continue;
            }

            Cache::lock(self::LOCK_NAME . '-' . $cmsBranch, self::LOCK_SECONDS)->block(
                self::LOCK_SECONDS,
                function () use ($files, $dir) {
                    $files->deleteDirectory($dir);
                }
            );

            Log::info(sprintf(
                'Deleted portal implementation of CMS branch %s, which no longer exists in Mesh',
                $cmsBranch
            ));
            $deleted[] = $cmsBranch;
        }

        return $deleted;
    }

    /**
     * Get the folder for the portal implementation of the CMS branch.
     *
     * @param string $cmsBranch Global ID of the CMS branch
     * @return string
     */
    protected function getBranchDir(string $cmsBranch): string
    {
        return $this->stateDir . '/' . self::BRANCHES_DIR . '/' . basename($cmsBranch);
    }

    /**
     * Extract the package of the given portal implementation into the targets, if its checksum differs from the
     * checksum in the state of the state folder.
     *
     * @param array|null $node Portal implementation as returned by {@see IMPLEMENTATION_QUERY}
     * @param string|null $cmsBranch Global ID of the CMS branch, null for the default portal implementation
     * @param array $targets Map of package folder names to the target paths
     * @param string $stateDir Folder for the state, the temporary files and the backups of the static folder
     * @return string STATUS_NOT_FOUND, STATUS_UNCHANGED or STATUS_UPDATED
     * @throws \Throwable
     */
    protected function load(?array $node, ?string $cmsBranch, array $targets, string $stateDir): string
    {
        $keyword = $this->getKeyword();
        $project = $this->portalPhp->config('projectName');
        $client = $this->portalPhp->getAdminMeshClient();
        $location = $cmsBranch === null
            ? sprintf('Mesh project %s', $project)
            : sprintf('Mesh project %s for CMS branch %s', $project, $cmsBranch);
        $fallback = $cmsBranch === null ? 'using local files' : 'using the default portal implementation';

        if ($node === null) {
            $message = sprintf(
                'Portal implementation %s (schema %s) not found in %s, %s',
                $keyword,
                $this->getSchema(),
                $location,
                $fallback
            );

            if ($cmsBranch === null) {
                Log::warning($message);
            } else {
                Log::debug($message);
            }

            return self::STATUS_NOT_FOUND;
        }

        $uuid = $node['uuid'];
        $package = Arr::get($node, 'fields.' . self::FIELD_PACKAGE);

        if (empty($package) || empty($package['binaryUuid'])) {
            Log::warning(sprintf(
                'Portal implementation %s (%s) in %s has no package, %s',
                $keyword,
                $uuid,
                $location,
                $fallback
            ));
            return self::STATUS_NOT_FOUND;
        }

        $checksum = $package['sha512sum'] ?? null;

        if ($checksum !== null && $checksum === Arr::get($this->readState($stateDir), 'checksum')) {
            return self::STATUS_UNCHANGED;
        }

        Log::info(sprintf(
            'Downloading package %s of portal implementation %s (%s) from %s',
            $package['fileName'] ?? '',
            $keyword,
            $uuid,
            $location
        ));

        if (!is_dir($stateDir)) {
            mkdir($stateDir, 0777, true);
        }

        // tempnam() would fall back to the system's temporary directory (with a notice) and leave the file there
        if (!is_writable($stateDir)) {
            throw new PortalPhpException(sprintf('The folder %s is not writable', $stateDir));
        }

        $zipFile = tempnam($stateDir, 'package-');

        try {
            $this->downloadPackage($client, $project, $uuid, $node['language'] ?? null, $zipFile);
            $this->extractor->extract($zipFile, $targets, $stateDir);
        } finally {
            @unlink($zipFile);
        }

        $this->writeState(['keyword' => $keyword, 'uuid' => $uuid, 'checksum' => $checksum], $stateDir);

        return self::STATUS_UPDATED;
    }

    /**
     * Find the published implementation nodes with the configured keyword among the children of the project root node
     * (default branch), using a GraphQL query filtering by schema name and keyword.
     *
     * @return array The nodes as returned by {@see IMPLEMENTATION_QUERY}
     * @throws PortalPhpException When the query returned errors
     */
    protected function findImplementations(): array
    {
        $keyword = $this->getKeyword();
        $query = str_replace(self::SCHEMA_PLACEHOLDER, $this->getSchema(), self::IMPLEMENTATION_QUERY);
        $response = $this->portalPhp->getAdminMeshClient()->graphQL(
            $this->portalPhp->config('projectName'),
            ['query' => $query, 'variables' => ['keyword' => $keyword]],
            ['version' => 'published']
        )->send()->toArray();

        if (!empty($response['errors'])) {
            throw new PortalPhpException(sprintf(
                'Could not load portal implementation %s: %s',
                $keyword,
                implode(', ', array_map(function ($error) {
                    return $error['message'] ?? json_encode($error);
                }, $response['errors']))
            ));
        }

        return Arr::get($response, 'data.rootNode.children.elements') ?: [];
    }

    /**
     * Select the portal implementation of the given CMS branch.
     *
     * @param array $nodes Portal implementations as returned by {@see findImplementations()}
     * @param string|null $cmsBranch Global ID of the CMS branch, null for the default portal implementation (empty
     *      field "branch")
     * @return array|null The portal implementation
     */
    protected function select(array $nodes, ?string $cmsBranch): ?array
    {
        $branch = $cmsBranch ?? '';
        $matches = array_values(array_filter($nodes, function ($node) use ($branch) {
            return is_array($node) && $this->branchOf($node) === $branch;
        }));

        if (empty($matches)) {
            return null;
        }

        if (count($matches) > 1) {
            Log::warning(sprintf(
                'Found %d portal implementations with keyword %s, using %s',
                count($matches),
                $this->getKeyword(),
                $matches[0]['uuid']
            ));
        }

        return $matches[0];
    }

    /**
     * Get the value of the field "branch" of the portal implementation.
     *
     * @param array $node Portal implementation as returned by {@see IMPLEMENTATION_QUERY}
     * @return string Global ID of the CMS branch, empty for the default portal implementation
     */
    protected function branchOf(array $node): string
    {
        return (string) (Arr::get($node, 'fields.' . self::FIELD_BRANCH) ?? '');
    }

    /**
     * Download the published package of the node into the given file.
     *
     * The Mesh client does not implement downloadBinaryField(), so the request for the node is changed into a
     * request for its binary field (keeping the authentication of the client).
     *
     * @param MeshClient $client
     * @param string $project
     * @param string $uuid
     * @param string|null $language
     * @param string $file
     */
    protected function downloadPackage(
        MeshClient $client,
        string $project,
        string $uuid,
        ?string $language,
        string $file
    ) {
        $nodeRequest = $client->findNodeByUuid($project, $uuid);
        $uri = $nodeRequest->getUri();
        $path = rtrim($uri->getPath(), '/') . '/binary/' . self::FIELD_PACKAGE;
        $request = $nodeRequest->withUri($uri->withPath($path));
        $query = ['version' => 'published'];

        if (!empty($language)) {
            $query['lang'] = $language;
        }

        $client->send($request, ['query' => $query, 'sink' => $file]);
    }

    /**
     * Clear the full response cache (if enabled), so that no pages rendered with the old portal implementation are
     * served. Blade views and GraphQL queries are recompiled automatically, because their files changed.
     */
    protected function clearCaches()
    {
        if (config('portal.cache.http.enabled') && array_key_exists('httpcache:clear', Artisan::all())) {
            Artisan::call('httpcache:clear');
        }
    }

    /**
     * @param string|null $stateDir State folder, null for the state folder of the default portal implementation
     * @return array
     */
    protected function readState(?string $stateDir = null): array
    {
        $file = ($stateDir ?? $this->stateDir) . '/' . self::STATE_FILE;

        return is_file($file) ? (json_decode(file_get_contents($file), true) ?: []) : [];
    }

    /**
     * @param array $state
     * @param string|null $stateDir State folder, null for the state folder of the default portal implementation
     */
    protected function writeState(array $state, ?string $stateDir = null)
    {
        $stateDir = $stateDir ?? $this->stateDir;

        if (!is_dir($stateDir)) {
            mkdir($stateDir, 0777, true);
        }

        file_put_contents($stateDir . '/' . self::STATE_FILE, json_encode($state, JSON_PRETTY_PRINT));
    }
}
