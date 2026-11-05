/* Прокладка для libskiko (собран под glibc) в процессе на musl.
 * Два вида символов, которых в musl нет:
 *  - __pthread_key_create: слабая ссылка, по которой libstdc++ из glibc
 *    решает, есть ли в процессе потоки. Без неё std::call_once и мьютексы
 *    считают, что потоков нет, и ICU внутри Skia падает на первом же тексте;
 *  - __*_chk: «укреплённые» варианты строковых функций (_FORTIFY_SOURCE).
 *    Здесь они сводятся к обычным с той же проверкой длины буфера.
 */
#include <pthread.h>
#include <setjmp.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int __pthread_key_create(pthread_key_t *key, void (*dtor)(void *)) {
    return pthread_key_create(key, dtor);
}

static void overflow(void) { abort(); }

void *__memcpy_chk(void *d, const void *s, size_t n, size_t dlen) { if (n > dlen) overflow(); return memcpy(d, s, n); }
void *__memmove_chk(void *d, const void *s, size_t n, size_t dlen) { if (n > dlen) overflow(); return memmove(d, s, n); }
void *__memset_chk(void *d, int c, size_t n, size_t dlen) { if (n > dlen) overflow(); return memset(d, c, n); }
char *__strcpy_chk(char *d, const char *s, size_t dlen) { if (strlen(s) + 1 > dlen) overflow(); return strcpy(d, s); }
char *__strncpy_chk(char *d, const char *s, size_t n, size_t dlen) { if (n > dlen) overflow(); return strncpy(d, s, n); }
char *__strcat_chk(char *d, const char *s, size_t dlen) { if (strlen(d) + strlen(s) + 1 > dlen) overflow(); return strcat(d, s); }
size_t __fread_chk(void *p, size_t plen, size_t size, size_t n, FILE *f) { if (size && n > plen / size) overflow(); return fread(p, size, n, f); }
void __longjmp_chk(jmp_buf env, int val) { longjmp(env, val); }

int __vsnprintf_chk(char *s, size_t n, int flag, size_t slen, const char *fmt, va_list ap) { (void)flag; if (n > slen) overflow(); return vsnprintf(s, n, fmt, ap); }
int __snprintf_chk(char *s, size_t n, int flag, size_t slen, const char *fmt, ...) { va_list ap; va_start(ap, fmt); int r = __vsnprintf_chk(s, n, flag, slen, fmt, ap); va_end(ap); return r; }
int __sprintf_chk(char *s, int flag, size_t slen, const char *fmt, ...) { (void)flag; va_list ap; va_start(ap, fmt); int r = vsnprintf(s, slen, fmt, ap); va_end(ap); if ((size_t)r >= slen) overflow(); return r; }
int __vfprintf_chk(FILE *f, int flag, const char *fmt, va_list ap) { (void)flag; return vfprintf(f, fmt, ap); }
int __fprintf_chk(FILE *f, int flag, const char *fmt, ...) { va_list ap; va_start(ap, fmt); int r = vfprintf(f, fmt, ap); va_end(ap); return r; }
