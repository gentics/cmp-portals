<?php

namespace Gentics\PortalPhp\Features\PortalVersion\Http\Controllers;

use Gentics\PortalPhp\Http\Controllers\BaseController;
use Gentics\PortalPhp\PortalPhp;

use Illuminate\Support\Arr;

class PortalVersionController extends BaseController
{
    /**
     * Version information
     *
     * Returns the Portal | php version.
     *
     * The request must contain an `Authorization` header of the form `Bearer <token>`,
     * where the token is a Mesh API key. The request is only allowed when the
     * respective Mesh user has update permission on the configured Mesh project.
     *
     * @group Version
     * @authenticated
     * @response 200 {"productName": "Gentics Portal | php", "productVersion": "3.5.0"}
     * @response 401 Request denied because the Mesh API key is invalid or lacks update permission on the project
     * @response 403 Request denied due to missing/invalid Authorization header
     *
     * @return \Illuminate\Http\Response|\Illuminate\Http\JsonResponse
     * @throws \Throwable
     */
    public function getVersion()
    {
        $path = request()->path();
        $auth = request()->header('authorization');
        $token = empty($auth) ? [] : explode(' ', $auth);

        if (sizeof($token) !== 2 || strtolower($token[0]) !== 'bearer' || $token[1] === '') {
            \Log::warning(
                sprintf("[VERSION] Forbidden request to %s: missing or invalid authorization header", $path)
            );
            return response(null, 403);
        }

        try {
            $portal = app()->make(PortalPhp::class);
            $client = $portal->createBaseMeshClient($token[1]);
            $res = $client->findProjectByName(config('portal.projectName'))->send();

            $body = json_decode($res->getBody()->getContents(), true);
            $updatePerm = Arr::get($body, 'permissions.update');

            if ($res->getStatusCode() !== 200 || $updatePerm !== true) {
                \Log::warning(
                    sprintf("[VERSION] Unauthorized request to %s: missing update permission on project", $path)
                );
                return response(null, 401);
            }
        } catch (\Throwable $e) {
            \Log::warning(
                sprintf("[VERSION] Unauthorized request to %s: %s", $path, $e->getMessage())
            );
            return response(null, 401);
        }

        \Log::debug(
            sprintf("[VERSION] Request to %s allowed", $path)
        );

        return response()->json([
            'productName' => $this->portalPhp->getProductName(),
            'productVersion' => $this->portalPhp->getProductVersion(),
        ]);
    }
}
