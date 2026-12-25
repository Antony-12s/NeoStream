package com.neostream.app.engine

import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.GLES30.*
import android.view.Surface
import java.nio.ByteBuffer

/** Render-thread only. Upload the published memfd slot without staging in an Android Bitmap. */
internal class GpuPresenter {
    private val display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
    private var context = EGL_NO_CONTEXT
    private var window = EGL_NO_SURFACE
    private val tmp = IntArray(2)
    private var width = 0
    private var height = 0
    private var program = 0
    private var cropLoc = -1
    private var strengthLoc = -1
    var enhanced = false
        private set
    val outputSize get() = "${tmp[0]}x${tmp[1]}"

    private fun compile(type: Int, src: String): Int {
        val shader = glCreateShader(type)
        glShaderSource(shader, src)
        glCompileShader(shader)
        val status = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { glGetShaderInfoLog(shader) }
        return shader
    }

    private fun createFilter(): Int {
        val vertex = compile(GL_VERTEX_SHADER, """#version 300 es
            uniform vec4 crop;
            out highp vec2 uv;
            void main() {
                vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                gl_Position = vec4(2.0*p-1.0, 0.0, 1.0);
                uv = mix(crop.xy, crop.zw, vec2(p.x, 1.0-p.y));
            }""")
        val fragment = compile(GL_FRAGMENT_SHADER, """#version 300 es
            precision highp float;
            uniform sampler2D pixels;
            uniform float gain;
            in highp vec2 uv;
            out vec4 color;
            float lum(vec3 c) { return dot(c, vec3(0.2126,0.7152,0.0722)); }
            void main() {
                vec2 stepUV = 1.0 / vec2(textureSize(pixels, 0));
                vec3 c = texture(pixels,uv).rgb;
                vec3 a = texture(pixels,uv+vec2(stepUV.x,0.0)).rgb;
                vec3 b = texture(pixels,uv-vec2(stepUV.x,0.0)).rgb;
                vec3 d = texture(pixels,uv+vec2(0.0,stepUV.y)).rgb;
                vec3 e = texture(pixels,uv-vec2(0.0,stepUV.y)).rgb;
                vec3 avg = 0.25*(a+b+d+e);
                float y = lum(c);
                float lo = min(min(lum(a),lum(b)), min(lum(d),lum(e)));
                float hi = max(max(lum(a),lum(b)), max(lum(d),lum(e)));
                float span = max(hi,y)-min(lo,y);
                float edge = smoothstep(0.035,0.16,span);
                // Ease flat compression noise. Sharpen luminance only and bound halos.
                vec3 base = mix(c,avg,(1.0-edge)*(0.26-0.20*gain));
                float detail = clamp((y-lum(avg))*gain*edge,-0.04,0.04);
                detail = clamp(detail, min(lo-y,0.0), max(hi-y,0.0));
                color = vec4(clamp(base+detail,0.0,1.0),1.0);
            }""")
        val id = glCreateProgram()
        glAttachShader(id, vertex)
        glAttachShader(id, fragment)
        glLinkProgram(id)
        glDeleteShader(vertex)
        glDeleteShader(fragment)
        val status = IntArray(1)
        glGetProgramiv(id, GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { glGetProgramInfoLog(id) }
        cropLoc = glGetUniformLocation(id,"crop")
        strengthLoc = glGetUniformLocation(id,"gain")
        return id
    }

    fun open(surface: Surface) {
        check(display != EGL_NO_DISPLAY && eglInitialize(display, tmp, 0, tmp, 1))
        val attrs = intArrayOf(EGL_SURFACE_TYPE, EGL_WINDOW_BIT, EGL_RENDERABLE_TYPE, 0x40,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_SAMPLE_BUFFERS, 0, EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1)
        check(eglChooseConfig(display, attrs, 0, configs, 0, 1, tmp, 0) && tmp[0] > 0)
        context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT)
        window = eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL_NONE), 0)
        check(window != EGL_NO_SURFACE && eglMakeCurrent(display,window,window,context))
        glGenTextures(1,tmp,0)
        glBindTexture(GL_TEXTURE_2D,tmp[0])
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE)
        program = runCatching { createFilter() }.onFailure {
            android.util.Log.w("NeoStreamPacing","Filter unavailable, using linear scaler",it)
        }.getOrDefault(0)
        glGenFramebuffers(1,tmp,1)
        glBindFramebuffer(GL_READ_FRAMEBUFFER,tmp[1])
        glFramebufferTexture2D(GL_READ_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,tmp[0],0)
        check(glGetError() == GL_NO_ERROR)
    }

    fun upload(buf: ByteBuffer, w: Int, h: Int, damage: FrameSlots.Damage? = null): Boolean {
        val partial = damage != null && width == w && height == h
        if (width != w || height != h) {
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,w,h,0,GL_RGBA,GL_UNSIGNED_BYTE,buf)
            check(glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
            width=w
            height=h
        } else if (damage != null) {
            val start = buf.position()
            try {
                buf.position(start + (damage.y*w + damage.x)*4)
                if (damage.w != w) glPixelStorei(GL_UNPACK_ROW_LENGTH,w)
                glTexSubImage2D(GL_TEXTURE_2D,0,damage.x,damage.y,damage.w,damage.h,GL_RGBA,GL_UNSIGNED_BYTE,buf)
            } finally {
                if (damage.w != w) glPixelStorei(GL_UNPACK_ROW_LENGTH,0)
                buf.position(start)
            }
        } else glTexSubImage2D(GL_TEXTURE_2D,0,0,0,w,h,GL_RGBA,GL_UNSIGNED_BYTE,buf)
        check(glGetError() == GL_NO_ERROR)
        return partial
    }

    fun present(crop: VideoZoomTransform.CropRect, gain: Float) {
        check(eglQuerySurface(display,window,EGL_WIDTH,tmp,0) && eglQuerySurface(display,window,EGL_HEIGHT,tmp,1))
        enhanced = false
        if (gain > 0f && program != 0) {
            glViewport(0,0,tmp[0],tmp[1])
            glUseProgram(program)
            glUniform4f(cropLoc,crop.left.toFloat()/width,crop.top.toFloat()/height,
                crop.right.toFloat()/width,crop.bottom.toFloat()/height)
            glUniform1f(strengthLoc,gain)
            glDrawArrays(GL_TRIANGLES,0,3)
            if (glGetError() == GL_NO_ERROR) {
                check(eglSwapBuffers(display,window))
                enhanced = true
                return
            }
            glUseProgram(0)
            glDeleteProgram(program)
            program = 0
        }
        // XWD rows start at the top. The GL window starts at the bottom.
        glBlitFramebuffer(crop.left,crop.top,crop.right,crop.bottom,0,tmp[1],tmp[0],0,
            GL_COLOR_BUFFER_BIT,GL_LINEAR)
        check(glGetError() == GL_NO_ERROR && eglSwapBuffers(display,window))
    }

    fun close() {
        if (display == EGL_NO_DISPLAY) return
        eglMakeCurrent(display,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT)
        if (window != EGL_NO_SURFACE) eglDestroySurface(display,window)
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display,context)
        eglTerminate(display)
        eglReleaseThread()
    }
}
