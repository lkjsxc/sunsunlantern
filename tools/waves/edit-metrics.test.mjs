import test from "node:test";
import assert from "node:assert/strict";
import { cellResponse, costs, markers, regionsOf, summarize } from "./edit-metrics.mjs";

function frame(id,value) {
  return {id,time:id / 4,bound:true,interval:250,worker:-1,radianceBytes:0,radianceWrites:0,maskBytes:0,
    samples:[value,value,0,1]};
}
function response(pre,values) {
  return cellResponse(frame(0,pre),values.map((v,i) => frame(i+1,v)),0,.1,.3);
}

test("unchanged positive endpoint still records a black transient",() => {
  const r = response(1,[1,0,1,1,1]);
  assert.equal(r.classification,"unaffected");
  assert.equal(r.max_relative_departure,1);
  assert.equal(r.went_black,true);
  assert.equal(r.first_confirmed_black,true);
  assert.equal(r.stable_black_confirm_ms,null);
  assert.equal(summarize([r]).unaffected_black,1);
});
test("one percent is affected and smaller endpoint variation stays in unaffected cohort",() => {
  assert.equal(response(100,[100,101,101,101]).classification,"affected");
  assert.equal(response(100,[100,100.9,100.9,100.9]).classification,"unaffected");
  assert.equal(response(0,[0,0,0,0]).max_relative_departure,null);
});
test("scope of first-sample proof and plateau survives a late leak",() => {
  const r = response(1,[1,0,0,.2,0,0,0]);
  assert.equal(r.first_confirmed_black,true);
  assert.equal(r.stable_black_confirm_ms,950);
  assert.equal(r.within_2pct_final_confirm_ms,950);
  assert.equal(r.reversal_count,1);
  assert.ok(Math.abs(r.max_reversal_net-.2) < 1e-10);
  assert.equal(r.endpoint_stable,true);
});
test("a missing or unbound value cannot count as retained illumination",() => {
  const frames = [frame(1,1),frame(3,1),frame(4,1)];
  assert.equal(cellResponse(frame(0,1),frames,0,.1,.3).continuous,false);
  frames[1] = {...frame(2,0),bound:false};
  assert.equal(cellResponse(frame(0,1),frames,0,.1,.3).went_black,null);
});
test("costs count each observed frame or worker slice once",() => {
  const c = costs([frame(1,1),{...frame(2,1),worker:3,radianceBytes:21,radianceWrites:2},
    {...frame(3,1),worker:1,radianceBytes:12,radianceWrites:1}]);
  assert.equal(c.worker_slices,2); assert.equal(c.worker_sum_ms,4);
  assert.equal(c.radiance_bytes,33); assert.equal(c.radiance_writes,3);
  assert.equal(c.worker_p95_ms,2.9);
});
test("registered areas distinguish closed witnesses from the other lit room and meadow",() => {
  const regions = {closed_room:[5,5,8,8], outside_strip:[5,17,12,18], second_room:[17,6,21,9]};
  assert.deepEqual(regionsOf(regions,[6,160,6]),["closed_room"]);
  assert.deepEqual(regionsOf(regions,[18,160,6]),["second_room"]);
  assert.deepEqual(regionsOf(regions,[6,160,18]),["outside_strip"]);
  assert.deepEqual(regionsOf(regions,[9,160,8]),[]);
});
test("confirmation timestamps preserve nanosecond differences across large epochs",() => {
  const epoch = 10n ** 17n;
  assert.equal(markers("edit-confirmed\t100000000001000000",epoch).get("edit-confirmed"),.001);
  assert.throws(() => markers("a\t1\na\t2",0n));
});

test("a later observation gap cannot erase a directly measured first-frame black",() => {
  const frames = [frame(1,1),frame(2,0),{...frame(3,NaN)},frame(4,0),frame(5,0),frame(6,0)];
  const r = cellResponse(frame(0,1),frames,0,.1,.3);
  assert.equal(r.first_confirmed_black,true);
  assert.equal(r.went_black,true);
  assert.equal(r.continuous,false);
  assert.equal(r.stable_black_confirm_ms,700);
  assert.equal(r.first_change_cmd_ms,400);
  assert.equal(r.within_2pct_final_confirm_ms,700);
  assert.equal(r.max_step_net,null);
  assert.equal(r.post_confirm_unknown,1);
});
