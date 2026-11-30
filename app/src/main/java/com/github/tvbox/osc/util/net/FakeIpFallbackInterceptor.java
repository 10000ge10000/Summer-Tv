package com.github.tvbox.osc.util.net;

import java.io.IOException;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

/**
 * FakeIP 绕过直连失败自动回退拦截器。
 *
 * <p>仅当本次请求域名刚通过 {@link PublicNetworkDns} 绕过了 198.18/15 FakeIP，且直连抛出 {@link IOException} 时，
 * 将该域名加入 30 分钟系统代理回退名单并当场透明重试一次，确保海外源站或需代理节点不会因绕过旁路由而打不开。
 */
public final class FakeIpFallbackInterceptor implements Interceptor {

    private final PublicNetworkDns dns;

    public FakeIpFallbackInterceptor(PublicNetworkDns dns) {
        this.dns = dns;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        String host = request.url().host();
        try {
            return chain.proceed(request);
        } catch (IOException e) {
            if (dns != null && !chain.call().isCanceled() && dns.wasBypassedRecently(host)) {
                dns.markFallbackToSystem(host);
                return chain.proceed(request);
            }
            throw e;
        }
    }
}
