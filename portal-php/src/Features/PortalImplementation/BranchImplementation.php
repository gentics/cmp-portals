<?php

namespace Gentics\PortalPhp\Features\PortalImplementation;

use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\View;
use Throwable;

/**
 * Uses the portal implementation of a CMS branch for the current request.
 *
 * The CMS publishes the portal implementation of a CMS branch as an additional node with the global ID of the CMS
 * branch in the field "branch". For requests with the query parameter cmsBranch, {@see useBranch()} loads this
 * portal implementation (see {@see PortalImplementationService::syncBranch()}) and uses its folders before the
 * folders of the default portal implementation:
 * - views: the folder is prepended to the locations of the view finder,
 * - graphql: {@see resolve()} is used by the GraphQL loaders,
 * - lang: the folder is added to the translation loader (its translations override the default ones),
 * - static: {@see resolve()} is used by the StaticController.
 * Files, which do not exist in a folder of the branch, are taken from the folders of the default portal implementation.
 */
class BranchImplementation
{
    /**
     * @var array|null Map of package folder names to the folders of the branch, null when no branch is used
     */
    protected $paths = null;

    /**
     * @var PortalImplementationService
     */
    protected $service;

    /**
     * @param PortalImplementationService $service
     */
    public function __construct(PortalImplementationService $service)
    {
        $this->service = $service;
    }

    /**
     * Load the portal implementation of the given CMS branch and use it for the current request. When it cannot be
     * loaded, an error is logged and the default portal implementation is used.
     *
     * @param string $cmsBranch Global ID of the CMS branch
     * @param bool $force true to always check for changes (preview), false to only load the portal implementation,
     *      when it was not loaded before (static files)
     * @return bool true when the portal implementation of the branch is used
     */
    public function useBranch(string $cmsBranch, bool $force): bool
    {
        try {
            $paths = $this->service->syncBranch($cmsBranch, $force);
        } catch (Throwable $e) {
            Log::error(sprintf(
                'Could not load portal implementation %s of CMS branch %s, using the default portal implementation: %s',
                $this->service->getKeyword(),
                $cmsBranch,
                $e->getMessage()
            ));
            return false;
        }

        if ($paths === null) {
            return false;
        }

        $this->apply($paths);

        return true;
    }

    /**
     * Use the given folders for the current request.
     *
     * @param array $paths Map of package folder names to the folders
     */
    public function apply(array $paths)
    {
        $this->paths = $paths;

        $views = $paths[PortalImplementationExtractor::FOLDER_VIEWS] ?? null;
        if ($views !== null && is_dir($views)) {
            $finder = View::getFinder();
            $finder->prependLocation($views);
            $finder->flush();
        }

        $lang = $paths[PortalImplementationExtractor::FOLDER_LANG] ?? null;
        if ($lang !== null && is_dir($lang)) {
            $translator = app('translator');
            $loader = $translator->getLoader();

            // The translations of the paths added last override the others
            if (method_exists($loader, 'addPath')) {
                $loader->addPath($lang);
            }
            if (method_exists($loader, 'addJsonPath')) {
                $loader->addJsonPath($lang);
            }
            $translator->setLoaded([]);
        }
    }

    /**
     * Check whether the portal implementation of a CMS branch is used for the current request.
     *
     * @return bool
     */
    public function isUsed(): bool
    {
        return $this->paths !== null;
    }

    /**
     * Get the file in the given folder of the portal implementation of the CMS branch.
     *
     * @param string $folder Package folder name, e.g. "graphql"
     * @param string $path Path of the file relative to the folder
     * @return string|null The file, or null, when no branch is used or it does not contain the file
     */
    public function resolve(string $folder, string $path): ?string
    {
        if ($this->paths === null || empty($this->paths[$folder])) {
            return null;
        }

        $root = realpath($this->paths[$folder]);
        $file = $root === false ? false : realpath($root . '/' . ltrim($path, '/'));

        // Only files inside the folder
        if ($file === false || !is_file($file) || strpos($file, $root . DIRECTORY_SEPARATOR) !== 0) {
            return null;
        }

        return $file;
    }
}
