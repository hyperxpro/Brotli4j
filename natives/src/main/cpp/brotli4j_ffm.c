/* Brotli4j-specific FFM entry points. Keep the underlying Brotli symbols local
 * so neither lookup nor native symbol interposition can select another build. */
#include <brotli/decode.h>
#include <brotli/encode.h>
#include "dictionary.h"

#if defined(_WIN32)
/* Exported by brotli.def; use the C calling convention, not JNICALL. */
#define BROTLI4J_EXPORT
#else
#define BROTLI4J_EXPORT __attribute__((visibility("default")))
#endif

BROTLI4J_EXPORT const BrotliDictionary* brotli4j_BrotliGetDictionary(void) {
  return BrotliGetDictionary();
}

BROTLI4J_EXPORT void brotli4j_BrotliSetDictionaryData(const uint8_t* data) {
  BrotliSetDictionaryData(data);
}

BROTLI4J_EXPORT BrotliDecoderState* brotli4j_BrotliDecoderCreateInstance(
    brotli_alloc_func alloc_func, brotli_free_func free_func, void* opaque) {
  return BrotliDecoderCreateInstance(alloc_func, free_func, opaque);
}

BROTLI4J_EXPORT void brotli4j_BrotliDecoderDestroyInstance(BrotliDecoderState* state) {
  BrotliDecoderDestroyInstance(state);
}

BROTLI4J_EXPORT BrotliDecoderResult brotli4j_BrotliDecoderDecompressStream(
    BrotliDecoderState* state, size_t* available_in, const uint8_t** next_in,
    size_t* available_out, uint8_t** next_out, size_t* total_out) {
  return BrotliDecoderDecompressStream(
      state, available_in, next_in, available_out, next_out, total_out);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliDecoderHasMoreOutput(const BrotliDecoderState* state) {
  return BrotliDecoderHasMoreOutput(state);
}

BROTLI4J_EXPORT const uint8_t* brotli4j_BrotliDecoderTakeOutput(
    BrotliDecoderState* state, size_t* size) {
  return BrotliDecoderTakeOutput(state, size);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliDecoderIsFinished(const BrotliDecoderState* state) {
  return BrotliDecoderIsFinished(state);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliDecoderAttachDictionary(
    BrotliDecoderState* state, BrotliSharedDictionaryType type, size_t data_size,
    const uint8_t* data) {
  return BrotliDecoderAttachDictionary(state, type, data_size, data);
}

BROTLI4J_EXPORT BrotliEncoderState* brotli4j_BrotliEncoderCreateInstance(
    brotli_alloc_func alloc_func, brotli_free_func free_func, void* opaque) {
  return BrotliEncoderCreateInstance(alloc_func, free_func, opaque);
}

BROTLI4J_EXPORT void brotli4j_BrotliEncoderDestroyInstance(BrotliEncoderState* state) {
  BrotliEncoderDestroyInstance(state);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliEncoderSetParameter(
    BrotliEncoderState* state, BrotliEncoderParameter param, uint32_t value) {
  return BrotliEncoderSetParameter(state, param, value);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliEncoderCompressStream(
    BrotliEncoderState* state, BrotliEncoderOperation op, size_t* available_in,
    const uint8_t** next_in, size_t* available_out, uint8_t** next_out, size_t* total_out) {
  return BrotliEncoderCompressStream(
      state, op, available_in, next_in, available_out, next_out, total_out);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliEncoderHasMoreOutput(BrotliEncoderState* state) {
  return BrotliEncoderHasMoreOutput(state);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliEncoderIsFinished(BrotliEncoderState* state) {
  return BrotliEncoderIsFinished(state);
}

BROTLI4J_EXPORT const uint8_t* brotli4j_BrotliEncoderTakeOutput(
    BrotliEncoderState* state, size_t* size) {
  return BrotliEncoderTakeOutput(state, size);
}

BROTLI4J_EXPORT BrotliEncoderPreparedDictionary* brotli4j_BrotliEncoderPrepareDictionary(
    BrotliSharedDictionaryType type, size_t data_size, const uint8_t* data, int quality,
    brotli_alloc_func alloc_func, brotli_free_func free_func, void* opaque) {
  return BrotliEncoderPrepareDictionary(
      type, data_size, data, quality, alloc_func, free_func, opaque);
}

BROTLI4J_EXPORT void brotli4j_BrotliEncoderDestroyPreparedDictionary(
    BrotliEncoderPreparedDictionary* dictionary) {
  BrotliEncoderDestroyPreparedDictionary(dictionary);
}

BROTLI4J_EXPORT BROTLI_BOOL brotli4j_BrotliEncoderAttachPreparedDictionary(
    BrotliEncoderState* state, const BrotliEncoderPreparedDictionary* dictionary) {
  return BrotliEncoderAttachPreparedDictionary(state, dictionary);
}
