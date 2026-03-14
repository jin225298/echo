package com.signinput.ime.data.remote

import retrofit2.http.Body
import retrofit2.http.POST

/**
 * 优化 API 接口定义（ARCH §6.1）
 * POST /api/v1/optimize
 */
interface OptimizeApiService {

    @POST("api/v1/optimize")
    suspend fun optimize(@Body request: OptimizeRequest): OptimizeResponse
}

/**
 * 用户管理 API 接口定义（ARCH §6.3）
 */
interface UserApiService {

    @POST("api/v1/user/register")
    suspend fun register(@Body request: RegisterRequest): RegisterResponse

    @POST("api/v1/user/refresh")
    suspend fun refresh(): TokenRefreshResponse
}
