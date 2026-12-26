import assert from 'node:assert/strict';
import { test } from 'node:test';
import { edgeOf, fitWindow, compactBounds } from '../src/geometry.ts';

const primary = {position: {x: 0, y: 32}, size: {width: 1920, height: 1008}};
const left = {position: {x: -2560, y: -120}, size: {width: 2560, height: 1400}};
const rect = {x: 500, y: 300, width: 480, height: 760};

test('only the two vertical edges trigger, excluding snapped full work areas', () => {
  assert.equal(edgeOf(rect, primary, 1), null);
  assert.equal(edgeOf({...rect, x: 16}, primary, 1), 'left');
  assert.equal(edgeOf({...rect, x: 1424}, primary, 1), 'right');
  assert.equal(edgeOf({...rect, x: 1423}, primary, 1), null);
  assert.equal(edgeOf({...rect, x: -100}, primary, 1), null);
  assert.equal(edgeOf({...rect, x: 0, width: 1920}, primary, 1), null);
});

test('negative coordinates, DPI and taskbar insets', () => {
  assert.equal(edgeOf({...rect, x: -2537}, left, 1.5), 'left');
  assert.equal(edgeOf({...rect, x: -496}, left, 1.5), 'right');
  const tab = compactBounds({...rect,y: 1210}, left, 1.5, 'right', true);
  assert.deepEqual(tab, {x:-69, y:1118, width:69, height:162});
  const peek = compactBounds(tab, left, 1.5, 'right', false);
  assert.deepEqual(peek, {x:-489, y:1148, width:489, height:102});
  assert.deepEqual(compactBounds(peek, left, 1.5, 'right', true), tab);
});

test('restore is visible after unplugging a monitor', () => {
  assert.deepEqual(fitWindow({...rect, x:-1900, y:-420}, primary), {...rect,x:0,y:32});
  assert.deepEqual(fitWindow({...rect,width:2500,height:1260},primary), {x:0,y:32,width:1920,height:1008});
});
