// Run with node tools/test_resume.cjs from the project root.
const fs = require("node:fs")
const vm = require("node:vm")
const assert = require("node:assert/strict")
const root = "app/src/main/assets/extensions/neostream-enhancer/"
const source = file => fs.readFileSync(root + file + ".js","utf8")
const unused = { addListener() {} }
const sender = {tab:{id:1},frameId:0}
async function test(url) {
  const resume = {url, duration:3600, position:900}
  let listener
  const browser = {
    webRequest: {onBeforeRequest:unused,onBeforeSendHeaders:unused},
    runtime: {getURL: x=>x,onMessage: {addListener(fn) {listener=fn}},
      sendMessage: msg => listener(msg,sender)}
  }
  vm.runInNewContext(source("background"),{browser,fetch:async()=>({
    ok:true,json:async()=>({resume,size:2,color:1,background:2,offset:1})
  })})
  const msg = {kind:"resume",url,duration:3600}
  assert.equal(await listener({...msg,url:url+"2"},sender),null)
  assert.equal(await listener({...msg,duration:30},sender),null)
  assert.equal(await listener(msg,{...sender,frameId:5}),undefined)
  assert.equal((await listener({kind:"subtitle"},sender)).size,2)
  const video = {currentTime:0, duration:3600, readyState:3, seekable:{length:1}}
  const script = source("content")
  const restore = vm.runInNewContext(script.slice(script.indexOf("const tried ="),script.lastIndexOf("pollPageReady();")) + "\nrestore",
    {location:new URL(url),browser,findPrimaryVideo:()=>video})
  const state = {isPlayerActive:true,url,durationSec:3600,currentTimeSec:0}
  restore({...state,isPlayerActive:false})
  restore({...state,currentTimeSec:1800})
  await new Promise(setImmediate)
  assert.equal(video.currentTime,0)
  restore(state)
  await new Promise(setImmediate)
  assert.equal(video.currentTime,900)
  assert.equal(await listener(msg,sender),null)
}
Promise.all(["www.netflix.com/watch/1","www.disneyplus.com/play/2","play.max.com/video/3","www.primevideo.com/detail/4"]
  .map(path=>test("https://"+path))).then(()=>console.log("4 synthetic resume scenarios passed"))
