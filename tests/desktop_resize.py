"""Exercise the patched SDK's two real ResizeSwap methods against fault-injected DXGI calls.

Run in an MSVC developer shell after applying the SDK patches:
python -B tests/desktop_resize.py --sdk sdk --build <scratch directory>
"""
import argparse
from pathlib import Path
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--sdk", type=Path, default=Path("sdk"))
parser.add_argument("--build", type=Path, required=True)
args = parser.parse_args()
args.build.mkdir(parents=True, exist_ok=True)
source = r'''
#include <cstdint>
#include <cassert>
#include <stdexcept>
#include <cstdio>
using HRESULT = int;
using HWND = void*;
struct RECT {int left, top, right, bottom;};
RECT dimensions{0,0,1920,1080};
bool available=true;
bool GetClientRect(HWND, RECT* rc){*rc=dimensions;return available;}
namespace app { HWND Window(){ return nullptr; } }
namespace logx { void Flush(){} }
int errors=0;
#define LOGE(...) ++errors
#define FAILED(x) ((x)<0)
enum {DXGI_FORMAT_UNKNOWN,DXGI_FORMAT_B8G8R8A8_UNORM,DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING,kFrames=3};
struct View {bool live=true; void Reset(){live=false;}};
struct Frame {int fence=1;};
struct Backend {
   uint64_t retry_resize_at_=0,presents_=0;
   bool reported_resize_failure_=false;
   uint32_t bb_w_=1280,bb_h_=720;
   bool tearing_=false,releaseDone=false,flushed=false;
   int waits=0, calls=0, rc=-1, viewResult=0;
   View bb_rtv_, bb_[kFrames];
   Frame frames_[kFrames];
   Backend *ctx_=this,*swap_=this,*dev_=this;
   void *bound_rt_=this,*bound_ds_=this;
   void OMSetRenderTargets(int,void*,void*){releaseDone=true;}
   void Flush(){flushed=true;}
   void WaitFence(int){assert(flushed);++waits;}
   int ResizeBuffers(int count,int,int,int,int){
       assert(flushed);
       if(count){assert(waits==kFrames); for(auto& b:bb_) assert(!b.live);}
       else {assert(!bb_rtv_.live && releaseDone && !bound_rt_ && !bound_ds_);}
       ++calls; waits=0; flushed=releaseDone=false; return rc;
   }
   int CreateBackBufferView(){bb_rtv_.live=true;return viewResult;}
   int CreateBackBufferViews(){for(auto& b:bb_)b.live=true;return viewResult;}
};
'''
for n in (11, 12):
    src = (args.sdk / f"runtime/gpu/d3d{n}.cpp").read_text(encoding="utf8")
    start = src.index(f"void D3D{n}Backend::ResizeSwap()")
    end = src.index("\n}", start) + 2
    source += f"struct D3D{n}Backend: Backend {{void ResizeSwap();}};\n"
    source += src[start:end] + "\n"
source += r'''
template<class B> void check(){
  B b; errors=0;
  dimensions.right=0;b.ResizeSwap();assert(!b.calls);
  dimensions.right=1920;available=false;b.ResizeSwap();assert(!b.calls);
  available=true;b.ResizeSwap();
  assert(b.calls==1 && b.bb_w_==1280 && b.bb_h_==720 && errors==1);
  assert(b.bb_rtv_.live); for(auto& v:b.bb_) assert(v.live);
  b.presents_=59;b.ResizeSwap();assert(b.calls==1);
  b.presents_=60;b.ResizeSwap();assert(b.calls==2 && errors==1);
  b.rc=0;b.presents_=120;b.ResizeSwap();
  assert(b.calls==3 && b.bb_w_==1920 && b.bb_h_==1080);
  b.ResizeSwap();assert(b.calls==3);
  dimensions.right=1024;b.viewResult=-2;
  try {b.ResizeSwap();assert(false);} catch(const std::runtime_error&){}
  assert(errors==2);
}
int main(){check<D3D11Backend>();check<D3D12Backend>();puts("D3D11 + D3D12 resize checks passed");}
'''
(args.build / "resize_test.cpp").write_text(source, encoding="utf8")
subprocess.run(["cl", "/nologo", "/EHsc", "/std:c++20", "resize_test.cpp"], cwd=args.build, check=True)
subprocess.run([str((args.build / "resize_test.exe").resolve())], cwd=args.build, check=True)
