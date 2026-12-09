package duke.conformance;

import java.util.NoSuchElementException;
import java.util.Optional;

final class Optional2 {

    static String factoriesAndPresence() {
        Optional<String> empty = Optional.empty();
        Optional<String> nullable = Optional.ofNullable(null);
        Optional<String> present = Optional.ofNullable("value");
        return empty.isPresent() + " " + empty.isEmpty() + " " + nullable.isEmpty() + " " + present.isPresent()
            + " " + present.isEmpty() + " " + present.get();
    }

    static String getAndDefaults() {
        String exception = "none";
        try {
            Optional.<String>empty().get();
        } catch (NoSuchElementException e) {
            exception = e.getClass().getName() + ":" + e.getMessage();
        }
        return Optional.of("present").orElse("fallback") + " " + Optional.<String>empty().orElse("fallback")
            + " " + exception;
    }

    static String orElseGetLaziness() {
        int[] calls = {0};
        String present = Optional.of("present").orElseGet(() -> {
            calls[0]++;
            return "generated";
        });
        String empty = Optional.<String>empty().orElseGet(() -> {
            calls[0]++;
            return "generated";
        });
        String nullSupplier = Optional.of("present").orElseGet(null);
        return present + " " + empty + " " + nullSupplier + " " + calls[0];
    }

    static String orElseThrowForms() {
        String noArg = "none";
        try {
            Optional.<String>empty().orElseThrow();
        } catch (NoSuchElementException e) {
            noArg = e.getClass().getName() + ":" + e.getMessage();
        }
        int[] calls = {0};
        String present = Optional.of("present").orElseThrow(() -> {
            calls[0]++;
            return new IllegalArgumentException("generated");
        });
        String supplied = "none";
        try {
            Optional.<String>empty().orElseThrow(() -> new IllegalArgumentException("custom"));
        } catch (IllegalArgumentException e) {
            supplied = e.getClass().getName() + ":" + e.getMessage();
        }
        return noArg + " " + present + " " + supplied + " " + calls[0];
    }

    static String mapAndFilter() {
        Optional<String> mapped = Optional.of("duke").map(String::toUpperCase);
        Optional<String> mappedNull = Optional.of("duke").map(value -> null);
        Optional<String> filtered = Optional.of("duke").filter(value -> value.length() == 4);
        Optional<String> rejected = Optional.of("duke").filter(value -> value.length() > 4);
        int[] calls = {0};
        Optional<String> emptyMapped = Optional.<String>empty().map(value -> {
            calls[0]++;
            return value;
        });
        Optional<String> emptyFiltered = Optional.<String>empty().filter(value -> {
            calls[0]++;
            return true;
        });
        return mapped + " " + mappedNull + " " + filtered + " " + rejected + " " + emptyMapped + " "
            + emptyFiltered + " " + calls[0];
    }

    static String ifPresentBehavior() {
        StringBuilder result = new StringBuilder();
        Optional.of("value").ifPresent(result::append);
        Optional.<String>empty().ifPresent(value -> result.append("unexpected"));
        Optional.<String>empty().ifPresent(null);
        String presentNullAction = "none";
        try {
            Optional.of("value").ifPresent(null);
        } catch (NullPointerException e) {
            presentNullAction = e.getClass().getName();
        }
        return result + " " + presentNullAction;
    }

    static String nullArguments() {
        String ofNull = "none";
        try {
            Optional.of(null);
        } catch (NullPointerException e) {
            ofNull = e.getClass().getName();
        }
        String emptyMapNull = "none";
        try {
            Optional.empty().map(null);
        } catch (NullPointerException e) {
            emptyMapNull = e.getClass().getName();
        }
        String emptyFilterNull = "none";
        try {
            Optional.empty().filter(null);
        } catch (NullPointerException e) {
            emptyFilterNull = e.getClass().getName();
        }
        return ofNull + " " + emptyMapNull + " " + emptyFilterNull;
    }

    static String equalityHashAndString() {
        Optional<String> value = Optional.of("duke");
        Optional<String> equal = Optional.of("duke");
        Optional<String> empty = Optional.empty();
        return value.equals(equal) + " " + value.equals(empty) + " " + empty.equals(Optional.empty()) + " "
            + value.equals("duke") + " "
            + (value.hashCode() == "duke".hashCode()) + " " + empty.hashCode() + " " + value + " " + empty;
    }
}