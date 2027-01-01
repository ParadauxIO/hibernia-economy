import { describe, it, expect, afterEach, vi } from 'vitest';
import { serverIdentity, shopMapUrl } from '@/lib/serverIdentity';

afterEach(() => vi.unstubAllEnvs());

describe('serverIdentity', () => {
  it('derives DemocracyCraft defaults for the blue theme', () => {
    const s = serverIdentity('blue');
    expect(s.name).toBe('DemocracyCraft');
    expect(s.ip).toBe('play.democracycraft.net');
    expect(s.map).toBe('https://map.democracycraft.net');
    expect(s.icon).toContain('dc-emblem');
  });

  it('derives StateCraft defaults for the red theme', () => {
    const s = serverIdentity('red');
    expect(s.name).toBe('StateCraft');
    expect(s.ip).toBe('play.mcstatecraft.com');
    expect(s.icon).toContain('sc-emblem');
  });

  it('derives BusinessCraft defaults for the yellow theme', () => {
    const s = serverIdentity('yellow');
    expect(s.name).toBe('BusinessCraft');
    expect(s.ip).toBe('play.mcbusinesscraft.com');
    expect(s.icon).toContain('bc-logo');
  });

  it('lets env vars override every field and strips a trailing slash from MAP_URL', () => {
    vi.stubEnv('SERVER_NAME', 'TestCraft');
    vi.stubEnv('SERVER_IP', 'play.test.example');
    vi.stubEnv('SERVER_ICON', 'https://test.example/icon.png');
    vi.stubEnv('MAP_URL', 'https://map.test.example/');
    const s = serverIdentity('blue');
    expect(s).toEqual({
      name: 'TestCraft',
      ip: 'play.test.example',
      icon: 'https://test.example/icon.png',
      map: 'https://map.test.example',
    });
  });
});

describe('shopMapUrl', () => {
  it('builds a BlueMap anchor with the lowercased world and the default close zoom (60)', () => {
    expect(shopMapUrl('https://map.democracycraft.net', 'NewHamilton', 1308, 102, 2945)).toBe(
      'https://map.democracycraft.net/#newhamilton:1308:102:2945:60:0:0:0:1:flat',
    );
  });

  it('fills in a link template, for a map that is not BlueMap', () => {
    expect(shopMapUrl(serverIdentity('yellow').map, 'New_World', 250, 70, -400)).toBe('https://map.mcbusinesscraft.com/?at=new_world/250,-400,60');
    expect(shopMapUrl('https://m/{world}?x={x}&y={y}&z={z}', 'a&b', 1, null, 3)).toBe('https://m/a%26b?x=1&y=64&z=3');
  });

  it('defaults a missing y to 64', () => {
    expect(shopMapUrl('https://m', 'world', 1, null, 3)).toBe('https://m/#world:1:64:3:60:0:0:0:1:flat');
  });

  it('returns null when world or x/z are missing', () => {
    expect(shopMapUrl('https://m', null, 1, 2, 3)).toBeNull();
    expect(shopMapUrl('https://m', 'world', null, 2, 3)).toBeNull();
    expect(shopMapUrl('https://m', 'world', 1, 2, null)).toBeNull();
  });
});
