package com.liskovsoft.sharedutils.okhttp.interceptors;

import androidx.annotation.NonNull;

import com.liskovsoft.sharedutils.okhttp.RequestScope;

import java.io.IOException;

import okhttp3.Call;
import okhttp3.Interceptor;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Okio;

/**
 * Adds each call to the scope of the task that makes it (see RequestScope), till the call is over: it failed, or its answer was read or
 * closed. Its answer's read can block too, so it's still cancelled with the task till then.<br/>
 * A task may never end: the remote control's listener makes calls for as long as the app runs, the live chat for as long as the stream
 * is watched. Kept till the task's end, they only added up, the failed ones too. TSWWYHMB: 379 of 384 MB used 42 min after the box's
 * boot, with no network and nothing opened, while the listener tried again and again.
 */
public class RequestScopeInterceptor implements Interceptor {
    @NonNull
    @Override
    public Response intercept(@NonNull Chain chain) throws IOException {
        RequestScope scope = RequestScope.current();

        if (scope == null) {
            return chain.proceed(chain.request());
        }

        Call call = chain.call();
        scope.add(call);

        try {
            Response response = chain.proceed(chain.request());
            ResponseBody body = response.body();

            if (body == null || body.contentLength() == 0) {
                scope.remove(call);
                return response;
            }

            return response.newBuilder()
                    .body(ResponseBody.create(body.contentType(), body.contentLength(), Okio.buffer(new ScopedSource(body, scope, call))))
                    .build();
        } catch (IOException | RuntimeException e) {
            scope.remove(call);
            throw e;
        }
    }

    /**
     * The answer's body: its call leaves the scope at its end, when its read fails, or when it's closed before
     */
    private static final class ScopedSource extends ForwardingSource {
        private final RequestScope mScope;
        private final Call mCall;

        ScopedSource(ResponseBody body, RequestScope scope, Call call) {
            super(body.source());
            mScope = scope;
            mCall = call;
        }

        @Override
        public long read(@NonNull Buffer sink, long byteCount) throws IOException {
            try {
                long count = super.read(sink, byteCount);

                if (count == -1) {
                    mScope.remove(mCall);
                }

                return count;
            } catch (IOException e) {
                mScope.remove(mCall);
                throw e;
            }
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                mScope.remove(mCall);
            }
        }
    }
}
