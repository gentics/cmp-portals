<?php

namespace Gentics\PortalPhp\Http\Controllers;

use Gentics\PortalPhp\Features\HttpCache\AppCache;
use Gentics\PortalPhp\Features\PortalImplementation\BranchImplementation;
use Gentics\PortalPhp\Features\PortalImplementation\PortalImplementationExtractor;
use Symfony\Component\Mime\MimeTypes;

/*
 * @group Public API
 */
class StaticController extends ContentController
{
    /**
     * Serve the static files of the portal implementation of a CMS branch.
     *
     * Requests for static files of a page rendered in a CMS branch have the query parameter cmsBranch. The web server
     * must pass these requests to the portal (see the documentation of the portal implementation), which serves the
     * file of the portal implementation of the CMS branch, or the file of the folder public/static, when the CMS branch
     * has no portal implementation or it does not contain the file.
     *
     * Requests without the query parameter are handled as before (by the content action).
     *
     * @group Content
     * @urlParam path string required Path of the static file Example: css/style.css
     * @queryParam cmsBranch string Global ID of the CMS branch Example: A547.12345
     * @response 200 <<binary>> the static file
     * @response 404 Static file does not exist
     *
     * @param string $path
     * @return mixed
     * @throws \Throwable
     */
    public function index(string $path = '/')
    {
        $cmsBranch = request()->query('cmsBranch');

        if (empty($cmsBranch)) {
            return parent::index('static/' . $path);
        }

        // The files of the CMS branch must not be cached together with the files of the default portal implementation
        AppCache::bypass();

        $file = $this->branchFile($cmsBranch, $path) ?? $this->defaultFile($path);

        abort_if($file === null, 404);

        $headers = ['Cache-Control' => 'private, no-cache'];

        // The content type is determined by the file extension (like the web server does for public/static), because
        // guessing it from the content returns text/plain for CSS and JavaScript files
        $contentType = MimeTypes::getDefault()->getMimeTypes(pathinfo($file, PATHINFO_EXTENSION))[0] ?? null;
        if ($contentType !== null) {
            $headers['Content-Type'] = $contentType;
        }

        return response()->file($file, $headers);
    }

    /**
     * Get the static file of the portal implementation of the CMS branch.
     *
     * @param string $cmsBranch Global ID of the CMS branch
     * @param string $path Path of the static file
     * @return string|null The file, or null, when the CMS branch has no portal implementation or it does not
     *      contain the file
     * @throws \Throwable
     */
    protected function branchFile(string $cmsBranch, string $path): ?string
    {
        $branchName = null;
        $channelUuid = request()->query('channelUuid');
        if (!empty($channelUuid)) {
            $branchName = $this->portalPhp->gcmsChannelUuidToBranchName($channelUuid);
        }

        $meshBranch = $this->portalPhp->cmsBranchToBranch($cmsBranch, $branchName);
        if ($meshBranch === null) {
            return null;
        }

        $branchImplementation = app(BranchImplementation::class);
        if (!$branchImplementation->useBranch($meshBranch, false)) {
            return null;
        }

        return $branchImplementation->resolve(PortalImplementationExtractor::FOLDER_STATIC, $path);
    }

    /**
     * Get the file of the folder public/static.
     *
     * @param string $path Path of the static file
     * @return string|null The file, or null when it does not exist
     */
    protected function defaultFile(string $path): ?string
    {
        $root = realpath(public_path('static'));
        $file = $root === false ? false : realpath($root . '/' . ltrim($path, '/'));

        // Only files inside the folder
        if ($file === false || !is_file($file) || strpos($file, $root . DIRECTORY_SEPARATOR) !== 0) {
            return null;
        }

        return $file;
    }
}
