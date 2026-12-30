package co.istad.dbaas.application.service.console;

final class Shell {

    /** The way back from the pod carries 1 MB. */
    private static final int MAX_BYTES = 700_000;

    private Shell() {}

    static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * Returns only what the program answers, and only its errors when it fails: both come back on one line, so a mere
     * warning would spoil the answer. A longer answer is cut off; the program then ends with a broken pipe (141).
     */
    static String run(String prepare, String program) {
        return "set -u\n" + prepare + "\nd=$(mktemp -d); trap 'rm -rf \"$d\"' EXIT\n"
                + "{ " + program + " 2> \"$d/errors\"; echo $? > \"$d/code\"; } | head -c " + MAX_BYTES + "\n"
                + "code=$(cat \"$d/code\" 2>/dev/null || echo 141)\n"
                + "[ \"$code\" = 0 ] || [ \"$code\" = 141 ] || { cat \"$d/errors\"; exit 1; }";
    }
}
