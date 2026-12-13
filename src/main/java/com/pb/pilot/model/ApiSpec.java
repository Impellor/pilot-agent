package com.pb.pilot.model;

import java.util.List;

/**
 * 接口规格。客户问的是「哪个接口」，不是「哪段话」，所以接口按一片一个接口切。
 */
public record ApiSpec(
        String apiId,
        String name,
        String method,
        String path,
        String product,
        String scene,
        List<String> params,
        List<String> errorCodes
) {
}
