package app.tenshu.windows

import java.util.Base64

/**
 * A real 16×16 HEIC (`sips -s format heic` on macOS: HEVC-coded, an `irot` box and an EXIF block with
 * orientation 1) — the image [WicImageDecoder.heifSupport] decodes to learn whether this PC reads an
 * iPhone photograph, and the fixture every HEIC test in the repo decodes (`HeicFixtures` in this
 * module's test fixtures).
 */
object HeifProbeSample {

    /** A fresh copy each call, so no caller can change what the probe decodes. */
    fun bytes(): ByteArray = Base64.getDecoder().decode(BASE64)

    private const val BASE64 =
        "AAAAJGZ0eXBoZWljAAAAAG1pZjFNaVBybWlhZk1pSEJoZWljAAABw21ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAHBp" +
            "Y3QAAAAAAAAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAAADnBpdG0AAAAAAAEA" +
            "AAA4aWluZgAAAAAAAgAAABVpbmZlAgAAAAABAABodmMxAAAAABVpbmZlAgAAAQACAABFeGlmAAAAABppcmVmAAAA" +
            "AAAAAA5jZHNjAAIAAQABAAAA5mlwcnAAAADFaXBjbwAAABNjb2xybmNseAACAAIABoAAAAAMY2xsaQDLAEAAAAAU" +
            "aXNwZQAAAAAAAAAQAAAAEAAAAAlpcm90AAAAABBwaXhpAAAAAAMICAgAAABxaHZjQwEDcAAAALAAAAAAAB7wAPz9" +
            "+PgAAAsDoAABABdAAQwB//8DcAAAAwCwAAADAAADAB5wJKEAAQAjQgEBA3AAAAMAsAAAAwAAAwAeoBQgQcCTDOIe" +
            "5FlU3AgIGAKiAAEACUQBwGFyyERTZAAAABlpcG1hAAAAAAAAAAEAAQaBAgMFhoQAAAAsaWxvYwAAAABEAAACAAEA" +
            "AAABAAACdQAAAOcAAgAAAAEAAAH3AAAAfgAAAAFtZGF0AAAAAAAAAXUAAAAGRXhpZgAATU0AKgAAAAgABQEGAAMA" +
            "AAABAAIAAAESAAMAAAABAAEAAAFCAAQAAAABAAACAAFDAAQAAAABAAACAIdpAAQAAAABAAAASgAAAAAAA6ABAAMA" +
            "AAABAAEAAKACAAQAAAABAAAAEKADAAQAAAABAAAAEAAAAAAAAADjKAGvoRYwGmG1UxXrw1rVoP4nlBgCHfR7QtW0" +
            "hF7TaMEsi2gXHEqr5SxnpS2CMKmPwWfTusglkmZQC4/h96+LY055nnnsEcf+HbYofT87VRG+tXit//f2aA1H8d9J" +
            "P2wTasEiUTfGLPEzDA6lzhw5Pouszy/644Byht2TX9dF9MI9V9MjBoIPbBF92tLRi5Ux391Hiq1PKxTArAwia7iC" +
            "J8yeiA7bznY9f+kH//5A3OdiZr9k++X+gDAZHBcWlIOahK58mmSbr2j6CjKxLOu7VU2ZoZVSFR436LP4w+dFfenV" +
            "5/g="
}
