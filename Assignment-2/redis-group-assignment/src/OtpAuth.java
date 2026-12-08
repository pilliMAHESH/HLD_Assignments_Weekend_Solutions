import java.security.SecureRandom;
import java.util.*;

final class OtpAuth {
    static final int OTP_TTL_SECONDS = 120, RESEND_COOLDOWN_SECONDS = 30, MAX_ATTEMPTS = 3, SESSION_TTL_SECONDS = 30 * 60;
    private static final SecureRandom RANDOM = new SecureRandom();
    record VerifyResult(String status, String token) {
    }

    /**
     * Generate six secure random digits; atomically enforce resend cooldown and replace the
     * previous code and attempt counter. Demo only: the code is printed.
     */
    static String requestOtp(String phone) {
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        Object ok = Redis.eval("""
                if not redis.call('SET', KEYS[1], '1', 'NX', 'EX', ARGV[1]) then
                    return 0
                end
                redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
                redis.call('DEL', KEYS[3])
                return 1
                """,
            List.of("otp:cooldown:" + phone, "otp:" + phone, "otp:attempts:" + phone), RESEND_COOLDOWN_SECONDS, code,
            OTP_TTL_SECONDS);
        if (!Long.valueOf(1).equals(ok)) throw new Http.ApiError(429, "Wait before requesting another code");
        System.out.println("[SMS to " + phone + "] Your QuickBite code is " + code);
        return code;
    }

    /**
     * Count attempts before checking the OTP. Atomically consume a correct code and create the
     * session so simultaneous verifications cannot both succeed.
     */
    static VerifyResult verifyOtp(String phone, String code) {
        String token = UUID.randomUUID().toString();
        String status = (String) Redis.eval("""
                local n = redis.call('INCR', KEYS[2])
                if n == 1 then
                    redis.call('EXPIRE', KEYS[2], ARGV[2])
                end
                if n > tonumber(ARGV[3]) then
                    return 'LOCKED'
                end
                local code = redis.call('GET', KEYS[1])
                if not code then return 'EXPIRED' end
                if code ~= ARGV[1] then return 'WRONG_CODE' end
                redis.call('DEL', KEYS[1], KEYS[2])
                redis.call('HSET', KEYS[3], 'phone', ARGV[4], 'createdAt', ARGV[5])
                redis.call('EXPIRE', KEYS[3], ARGV[6])
                return 'OK'
                """,
            List.of("otp:" + phone, "otp:attempts:" + phone, "session:" + token), code, OTP_TTL_SECONDS, MAX_ATTEMPTS,
            phone, System.currentTimeMillis(), SESSION_TTL_SECONDS);
        return new VerifyResult(status, "OK".equals(status) ? token : null);
    }

    /**
     * Read the hash and refresh its TTL atomically, giving active users sliding expiration.
     */
    static Map<String, String> session(String token) {
        if (token == null || token.isBlank()) return null;
        List<?> kv = (List<?>) Redis.eval("""
                local v = redis.call('HGETALL', KEYS[1])
                if #v > 0 then
                    redis.call('EXPIRE', KEYS[1], ARGV[1])
                end
                return v
                """,
            List.of("session:" + token), SESSION_TTL_SECONDS);
        if (kv.isEmpty()) return null;
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.size(); i += 2) out.put(kv.get(i).toString(), kv.get(i + 1).toString());
        return out;
    }

    /**
     * Delete the token so every API instance immediately loses that shared session.
     */
    static boolean logout(String token) {
        return token != null && Redis.num("DEL", "session:" + token) > 0;
    }

    private OtpAuth() {
    }
}
