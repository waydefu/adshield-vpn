# Shrinks core3d.frag for the APK: comments, indentation, spaces around operators, redundant zeros.
# "a - -b" keeps its spaces, because "--" would be a decrement.
s://.*$::
s/^[[:space:]]+//
s/[[:space:]]+$//
/^$/d
s/ *([*\/=<>(){},;?:&|!]+) */\1/g
s/ ([+-]) ([^+-])/\1\2/g
s/\b0\.([0-9])/.\1/g
s/([0-9])\.0\b/\1./g
