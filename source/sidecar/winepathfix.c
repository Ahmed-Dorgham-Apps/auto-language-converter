#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <spawn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

typedef void *(*dlopen_fn)(const char *, int);
typedef int (*execve_fn)(const char *, char *const[], char *const[]);
typedef int (*execv_fn)(const char *, char *const[]);
typedef int (*spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *, const posix_spawnattr_t *, char *const[], char *const[]);
typedef int (*open_fn)(const char *, int, ...);
typedef int (*openat_fn)(int, const char *, int, ...);
typedef FILE *(*fopen_fn)(const char *, const char *);
typedef int (*access_fn)(const char *, int);
static __thread int in_hook;
static __thread char loader_path[PATH_MAX];
static __thread char data_path[PATH_MAX];

static void trace(const char *kind,const char *from,const char *to){
    const char *log=getenv("RS_PATHFIX_LOG");if(!log||!*log)return;
    int fd=open(log,O_CREAT|O_WRONLY|O_APPEND,0600);if(fd<0)return;
    char line[PATH_MAX*2+128];int n=snprintf(line,sizeof(line),"%s: %s => %s\n",kind,from?from:"<null>",to?to:"<null>");
    if(n>0)(void)write(fd,line,(size_t)n<sizeof(line)?(size_t)n:sizeof(line));close(fd);
}
static const char *rewrite_dlopen(const char *path){
    static const char mark[]="/../lib/wine/aarch64-unix/";if(!path)return path;const char *p=strstr(path,mark);if(!p)return path;
    const char *root=getenv("RS_UNIX_MODULE_DIR");if(!root||!*root)return path;const char *name=p+sizeof(mark)-1;if(!*name||strchr(name,'/'))return path;
    int n=snprintf(loader_path,sizeof(loader_path),"%s/%s",root,name);if(n<=0||(size_t)n>=sizeof(loader_path))return path;
    static access_fn real_access;if(!real_access)real_access=(access_fn)dlsym(RTLD_NEXT,"access");
    if(!real_access||real_access(loader_path,R_OK)!=0)return path;trace("dlopen",path,loader_path);return loader_path;
}
static const char *rewrite_nls(const char *path){
    static const char mark[]="/share/wine/nls/";if(!path)return path;const char *p=strstr(path,mark);if(!p)return path;
    const char *root=getenv("RS_RUNTIME_ROOT");if(!root||!*root)return path;const char *name=p+sizeof(mark)-1;if(!*name||strchr(name,'/'))return path;
    int n=snprintf(data_path,sizeof(data_path),"%s/share/wine/nls/%s",root,name);if(n<=0||(size_t)n>=sizeof(data_path))return path;
    static access_fn real_access;if(!real_access)real_access=(access_fn)dlsym(RTLD_NEXT,"access");
    if(!real_access||real_access(data_path,R_OK)!=0)return path;trace("nls",path,data_path);return data_path;
}
static const char *rewrite_file_path(const char *path){
    const char *nls=rewrite_nls(path);if(nls!=path)return nls;if(!path)return path;
    const char *base=strrchr(path,'/');base=base?base+1:path;if(strcmp(base,"ntdll.dll"))return path;
    const char *sys=getenv("RS_SYSTEM32_DIR");if(!sys||!*sys)return path;
    int n=snprintf(data_path,sizeof(data_path),"%s/ntdll.dll",sys);if(n<=0||(size_t)n>=sizeof(data_path))return path;
    static access_fn real_access;if(!real_access)real_access=(access_fn)dlsym(RTLD_NEXT,"access");
    if(!real_access||real_access(data_path,R_OK)!=0)return path;trace("ntdll-file",path,data_path);return data_path;
}
void *dlopen(const char *filename,int flags){static dlopen_fn real_fn;if(!real_fn)real_fn=(dlopen_fn)dlsym(RTLD_NEXT,"dlopen");if(!real_fn)return NULL;if(in_hook)return real_fn(filename,flags);in_hook=1;const char *target=rewrite_dlopen(filename);in_hook=0;return real_fn(target,flags);}
int execve(const char *path,char *const argv[],char *const envp[]){static execve_fn real_fn;if(!real_fn)real_fn=(execve_fn)dlsym(RTLD_NEXT,"execve");if(!real_fn){errno=ENOSYS;return -1;}if(in_hook)return real_fn(path,argv,envp);in_hook=1;const char *target=path;const char *base=path?strrchr(path,'/'):NULL;base=base?base+1:path;if(base&&(!strcmp(base,"wine")||!strcmp(base,"wine-preloader")||!strcmp(base,"wineserver"))){const char *key=!strcmp(base,"wine")?"WINELOADER":!strcmp(base,"wine-preloader")?"WINEPRELOADER":"WINESERVER";const char *env=getenv(key);if(env&&*env&&access(env,X_OK)==0){target=env;trace("exec",path,target);}}in_hook=0;if(target==path)return real_fn(path,argv,envp);size_t n=0;while(argv&&argv[n]&&n<512)n++;char **copy=calloc(n+1,sizeof(char*));if(!copy){errno=ENOMEM;return -1;}copy[0]=(char*)target;for(size_t i=1;i<n;i++)copy[i]=argv[i];int rc=real_fn(target,copy,envp);int saved=errno;free(copy);errno=saved;return rc;}
int execv(const char *path,char *const argv[]){static execv_fn real_fn;if(!real_fn)real_fn=(execv_fn)dlsym(RTLD_NEXT,"execv");if(!real_fn){errno=ENOSYS;return -1;}if(in_hook)return real_fn(path,argv);in_hook=1;const char *target=path;const char *base=path?strrchr(path,'/'):NULL;base=base?base+1:path;if(base&&(!strcmp(base,"wine")||!strcmp(base,"wine-preloader")||!strcmp(base,"wineserver"))){const char *key=!strcmp(base,"wine")?"WINELOADER":!strcmp(base,"wine-preloader")?"WINEPRELOADER":"WINESERVER";const char *env=getenv(key);if(env&&*env&&access(env,X_OK)==0){target=env;trace("execv",path,target);}}in_hook=0;if(target==path)return real_fn(path,argv);size_t n=0;while(argv&&argv[n]&&n<512)n++;char **copy=calloc(n+1,sizeof(char*));if(!copy){errno=ENOMEM;return -1;}copy[0]=(char*)target;for(size_t i=1;i<n;i++)copy[i]=argv[i];int rc=real_fn(target,copy);int saved=errno;free(copy);errno=saved;return rc;}
int open(const char *path,int flags,...){static open_fn real_fn;if(!real_fn)real_fn=(open_fn)dlsym(RTLD_NEXT,"open");if(!real_fn){errno=ENOSYS;return -1;}mode_t mode=0;if(flags&O_CREAT){va_list ap;va_start(ap,flags);mode=(mode_t)va_arg(ap,int);va_end(ap);}const char *to=in_hook?path:rewrite_file_path(path);return (flags&O_CREAT)?real_fn(to,flags,mode):real_fn(to,flags);}
int openat(int dirfd,const char *path,int flags,...){static openat_fn real_fn;if(!real_fn)real_fn=(openat_fn)dlsym(RTLD_NEXT,"openat");if(!real_fn){errno=ENOSYS;return -1;}mode_t mode=0;if(flags&O_CREAT){va_list ap;va_start(ap,flags);mode=(mode_t)va_arg(ap,int);va_end(ap);}const char *to=in_hook?path:rewrite_file_path(path);return (flags&O_CREAT)?real_fn(dirfd,to,flags,mode):real_fn(dirfd,to,flags);}
FILE *fopen(const char *path,const char *mode){static fopen_fn real_fn;if(!real_fn)real_fn=(fopen_fn)dlsym(RTLD_NEXT,"fopen");if(!real_fn)return NULL;const char *to=in_hook?path:rewrite_file_path(path);return real_fn(to,mode);}
int access(const char *path,int mode){static access_fn real_fn;if(!real_fn)real_fn=(access_fn)dlsym(RTLD_NEXT,"access");if(!real_fn){errno=ENOSYS;return -1;}const char *to=in_hook?path:rewrite_file_path(path);return real_fn(to,mode);}
