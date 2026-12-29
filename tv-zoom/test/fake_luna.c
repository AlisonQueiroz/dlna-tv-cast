/* Stand-in for the TV's bus library, to run tv-zoom on a PC: answers from the main context, like the real one. */
/* Build: gcc -shared -fPIC -o libluna-service2.so.3 fake_luna.c -l:libglib-2.0.so.0 ; run with LD_LIBRARY_PATH=. */
typedef struct _C GMainContext; typedef struct _S GSource; typedef int gboolean;
GSource*g_timeout_source_new(unsigned); void g_source_set_callback(GSource*,gboolean(*)(void*),void*,void*); unsigned g_source_attach(GSource*,GMainContext*); void g_source_unref(GSource*);
#include <stdio.h>
#include <stdbool.h>
#include <string.h>
#include <stdlib.h>
typedef bool (*Cb)(void*,void*,void*);
static GMainContext *ctx; static unsigned long tok;
typedef struct { Cb f; void *d; char *t; } A;
bool LSErrorInit(void*e){ memset(e,0,28); return true; }
void LSErrorFree(void*e){}
bool LSRegister(const char*n,void**h,void*e){ *h=(void*)1; fprintf(stderr,"register %s\n",n); return true; }
bool LSGmainContextAttach(void*h,GMainContext*c,void*e){ ctx=c; return true; }
bool LSCallCancel(void*h,unsigned long t,void*e){ return true; }
const char*LSMessageGetPayload(void*m){ return (const char*)m; }
static gboolean go(void*p){ A*a=p; a->f(0,a->t,a->d); free(a->t); free(a); return 0; }
bool LSCallOneReply(void*h,const char*u,const char*p,Cb f,void*d,unsigned long*t,void*e){
  fprintf(stderr,"%s %s\n",u,p); *t=++tok;
  A*a=malloc(sizeof(A)); a->f=f; a->d=d;
  a->t=strdup(strstr(u,"getActivePipelines")
    ? (getenv("NOPHOTO")?"[]":"[{\"type\":\"photo\",\"id\":\"pipe-with-a-long-name-1\",\"is_foreground\":true,\"currentAppId\":\"com.webos.app.photovideo\"},{\"type\":\"media\",\"id\":\"video-1\",\"is_foreground\":true,\"currentAppId\":\"com.webos.app.photovideo\"}]")
    : "{\"returnValue\":true}");
  GSource*s=g_timeout_source_new(2); g_source_set_callback(s,go,a,0); g_source_attach(s,ctx); g_source_unref(s); return true; }
