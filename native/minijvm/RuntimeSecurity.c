#include "RuntimeSecurity.h"
#include "jvm_util.h"
#include "mbedtls/md.h"
#include "mbedtls/pk.h"

static int parse_rsa(mbedtls_pk_context *key, Instance *encoded) {
    return encoded && jarray_length(encoded) > 0 &&
           mbedtls_pk_parse_public_key(key, (const unsigned char *)jarray_body(encoded),
                                      (size_t)jarray_length(encoded)) == 0 &&
           mbedtls_pk_get_type(key) == MBEDTLS_PK_RSA;
}

static s32 valid_public_key(Runtime *runtime, JClass *clazz) {
    Instance *encoded = localvar_getRefer(runtime->localvar, 0);
    mbedtls_pk_context key;
    mbedtls_pk_init(&key);
    int valid = parse_rsa(&key, encoded);
    mbedtls_pk_free(&key);
    push_int(runtime->stack, valid);
    return RUNTIME_STATUS_NORMAL;
}

static s32 verify_sha256_rsa(Runtime *runtime, JClass *clazz) {
    Instance *encoded = localvar_getRefer(runtime->localvar, 0);
    Instance *digest = localvar_getRefer(runtime->localvar, 1);
    Instance *signature = localvar_getRefer(runtime->localvar, 2);
    mbedtls_pk_context key;
    mbedtls_pk_init(&key);
    int valid = digest && jarray_length(digest) == 32 && signature && jarray_length(signature) > 0 &&
                parse_rsa(&key, encoded) &&
                mbedtls_pk_verify(&key, MBEDTLS_MD_SHA256,
                                  (const unsigned char *)jarray_body(digest), 32,
                                  (const unsigned char *)jarray_body(signature),
                                  (size_t)jarray_length(signature)) == 0;
    mbedtls_pk_free(&key);
    push_int(runtime->stack, valid);
    return RUNTIME_STATUS_NORMAL;
}

static s32 hash_sha256(Runtime *runtime, JClass *clazz) {
    Instance *input = localvar_getRefer(runtime->localvar, 0);
    const mbedtls_md_info_t *sha256 = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    unsigned char digest[32];
    Instance *output = NULL;
    if (input && sha256 && mbedtls_md(sha256, (const unsigned char *)jarray_body(input),
                                     (size_t)jarray_length(input), digest) == 0) {
        output = jarray_create_by_type_index(runtime, sizeof digest, DATATYPE_BYTE);
        if (!output) return exception_throw_out_of_memory(runtime);
        memcpy(jarray_body(output), digest, sizeof digest);
    }
    push_ref(runtime->stack, output);
    return RUNTIME_STATUS_NORMAL;
}

void jp_runtime_security_register(MiniJVM *vm) {
    static java_native_method methods[] = {
        {"java/security/KeyFactory", "validPublicKey", "([B)Z", valid_public_key},
        {"java/security/Signature", "verifySha256Rsa", "([B[B[B)Z", verify_sha256_rsa},
        {"org/mini/crypt/Sha256", "hash", "([B)[B", hash_sha256},
    };
    native_reg_lib(vm, methods, sizeof methods / sizeof methods[0]);
}
