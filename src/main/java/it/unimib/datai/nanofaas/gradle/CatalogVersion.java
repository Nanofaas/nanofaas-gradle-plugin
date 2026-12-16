package it.unimib.datai.nanofaas.gradle;

import java.math.BigInteger;
import java.util.List;
import java.util.regex.Pattern;

import org.gradle.api.GradleException;

/** SemVer precedence including numeric prerelease identifiers and ignored build metadata. */
record CatalogVersion(List<BigInteger> numbers, List<String> prerelease) implements Comparable<CatalogVersion> {
    private static final String NUMBER = "(0|[1-9][0-9]*)";
    private static final String IDENTIFIERS = "([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)";
    private static final Pattern SEMVER = Pattern.compile(NUMBER + "\\." + NUMBER + "\\." + NUMBER
            + "(?:-" + IDENTIFIERS + ")?(?:\\+" + IDENTIFIERS + ")?");

    static CatalogVersion parse(String value) {
        var match = SEMVER.matcher(value);
        if (!match.matches()) throw new GradleException("Expected a SemVer version");
        List<String> pre = match.group(4) == null ? List.of() : List.of(match.group(4).split("\\."));
        if (pre.stream().anyMatch(id -> id.matches("0[0-9]+"))) throw new GradleException("Invalid SemVer prerelease");
        return new CatalogVersion(List.of(new BigInteger(match.group(1)), new BigInteger(match.group(2)),
                new BigInteger(match.group(3))), pre);
    }

    static void require(String value, String range) {
        var version = parse(value);
        if (range == null) return;
        if (!range.startsWith("[") || !range.endsWith(")")) throw new GradleException("Expected SDK interval [min,max)");
        String[] parts = range.substring(1,range.length()-1).split(",",-1);
        if (parts.length != 2 || version.compareTo(parse(parts[0].strip())) < 0
                || version.compareTo(parse(parts[1].strip())) >= 0) {
            throw new GradleException("Expected SDK version in " + range + ", observed " + value);
        }
    }

    @Override public int compareTo(CatalogVersion other) {
        for (int i = 0; i < numbers.size(); i++) {
            int order = numbers.get(i).compareTo(other.numbers.get(i));
            if (order != 0) return order;
        }
        if (prerelease.isEmpty() || other.prerelease.isEmpty())
            return Boolean.compare(prerelease.isEmpty(),other.prerelease.isEmpty());
        for (int i = 0; i < Math.min(prerelease.size(),other.prerelease.size()); i++) {
            String left = prerelease.get(i), right = other.prerelease.get(i);
            boolean lnum = left.matches("[0-9]+"), rnum = right.matches("[0-9]+");
            int order = lnum && rnum ? new BigInteger(left).compareTo(new BigInteger(right))
                    : lnum == rnum ? left.compareTo(right) : lnum ? -1 : 1;
            if (order != 0) return order;
        }
        return Integer.compare(prerelease.size(),other.prerelease.size());
    }
}
