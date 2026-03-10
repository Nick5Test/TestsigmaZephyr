package com.alten.testsigma.addons.hooks;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;

public class RateLimitInterceptor implements Interceptor {

    private final int maxRetries;
    private final long initialBackoffMillis;

    public RateLimitInterceptor(int maxRetries, long initialBackoffMillis) {
        this.maxRetries = maxRetries;
        this.initialBackoffMillis = initialBackoffMillis;
    }

    @Override
    public Response intercept(Chain chain) throws IOException {
        Request request = chain.request();
        Response response = chain.proceed(request);
        int tryCount = 0;
        long backoff = initialBackoffMillis;

        while (response.code() == 429 && tryCount < maxRetries) {
            ZephyrLogUtils.logToFile(
                    ZephyrLogUtils.FILE_LOG,
                    "RateLimitInterceptor – 429",
                    "Ricevuto 429 Too Many Requests, retry #" + (tryCount + 1),
                    "URL=" + request.url() + ", Retry-After=" + response.header("Retry-After"),
                    null
            );
            tryCount++;

            String ra = response.header("Retry-After");
            long waitMillis;
            if (ra != null) {
                try {
                    waitMillis = Long.parseLong(ra) * 1000L;
                } catch (NumberFormatException e) {
                    waitMillis = backoff;
                }
            } else {
                waitMillis = backoff;
            }
            response.close();

            try {
                Thread.sleep(waitMillis);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during backoff", ie);
            }

            backoff *= 2;
            response = chain.proceed(request);
        }

        return response;
    }
}
