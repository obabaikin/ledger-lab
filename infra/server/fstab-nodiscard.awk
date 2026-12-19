# Drops the discard option from the root filesystem's line; every other line passes through unchanged.
$1 !~ /^#/ && $2 == "/" {
  count = split($4, options, ",")
  kept = ""
  for (i = 1; i <= count; i++) {
    if (options[i] != "discard") kept = kept (kept == "" ? "" : ",") options[i]
  }
  if (kept != $4) {
    $4 = kept == "" ? "defaults" : kept
  }
}
{ print }
