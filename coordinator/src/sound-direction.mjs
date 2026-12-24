// Minecraft bearings turn clockwise from south. A sound gives one of eight
// directions relative to the listener, or "here" when there is no bearing.
export const SOUND_YAW = Object.freeze(Object.assign(Object.create(null), {
	front: 0, front_right: 45, right: 90, back_right: 135, back: 180, back_left: -135, left: -90, front_left: -45,
}));
