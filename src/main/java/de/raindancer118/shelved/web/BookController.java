package de.raindancer118.shelved.web;

import de.raindancer118.shelved.book.Book;
import de.raindancer118.shelved.book.BookInput;
import de.raindancer118.shelved.book.BookService;
import de.raindancer118.shelved.book.CoverStore;
import de.raindancer118.shelved.book.Isbn;
import de.raindancer118.shelved.book.Names;
import de.raindancer118.shelved.book.NotFoundException;
import de.raindancer118.shelved.library.CurrentUser;
import de.raindancer118.shelved.metadata.BookMetadata;
import de.raindancer118.shelved.metadata.MetadataService;
import de.raindancer118.shelved.placement.PlacementService;
import de.raindancer118.shelved.scan.RateLimiter;
import de.raindancer118.shelved.shelf.ShelfRepository;
import jakarta.validation.Valid;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api")
public class BookController {

    /** Missing JSON fields arrive as null (Jackson 3 refuses them for primitives). */
    public record AddByIsbn(String isbn, Boolean anotherCopy) {
    }

    public record Lookup(String isbn13, List<Views.BookSummary> owned, BookMetadata metadata) {
    }

    private final BookService books;
    private final MetadataService metadata;
    private final CoverStore covers;
    private final ShelfRepository shelves;
    private final de.raindancer118.shelved.metadata.RatingService ratings;
    private final RateLimiter limiter;

    public BookController(BookService books, MetadataService metadata, CoverStore covers, ShelfRepository shelves,
                          de.raindancer118.shelved.metadata.RatingService ratings, RateLimiter limiter) {
        this.limiter = limiter;
        this.ratings = ratings;
        this.books = books;
        this.metadata = metadata;
        this.covers = covers;
        this.shelves = shelves;
    }

    Map<UUID, Integer> shelfNumbers(String owner) {
        var list = shelves.findByOwnerIdOrderByPosition(owner);
        return java.util.stream.IntStream.range(0, list.size()).boxed()
                .collect(Collectors.toMap(i -> list.get(i).getId(), i -> i + 1));
    }

    @GetMapping("/books")
    public List<Views.BookSummary> list(Authentication auth, @RequestParam(defaultValue = "author") String sort,
                                        @RequestParam(required = false) String q) {
        String owner = Owner.of(auth);
        var numbers = shelfNumbers(owner);
        Comparator<Book> order = switch (sort) {
            case "title" -> Comparator.comparing(b -> Names.collationKey(b.getTitleSort()));
            case "added" -> Comparator.comparing(Book::getCreatedAt).reversed();
            default -> PlacementService.LIBRARY_ORDER;
        };
        String needle = q == null ? null : Names.collationKey(q);
        return books.all(owner).stream()
                .filter(b -> needle == null || needle.isBlank() || matches(b, needle))
                .sorted(order)
                .map(b -> Views.summary(b, numbers))
                .toList();
    }

    private static boolean matches(Book b, String needle) {
        String digits = needle.replaceAll("[^0-9x]", "");
        if (digits.length() >= 10 && b.getIsbn13() != null) {
            return Isbn.toIsbn13(digits).map(i -> i.equals(b.getIsbn13())).orElse(false);
        }
        String hay = Names.collationKey(String.join(" ", b.getTitle(), String.valueOf(b.getSubtitle()),
                String.join(" ", b.getAuthors()), String.valueOf(b.getIsbn13())));
        return java.util.Arrays.stream(needle.split("\\s+")).allMatch(hay::contains);
    }

    @GetMapping("/books/{id}")
    public Views.BookDetail get(Authentication auth, @PathVariable UUID id) {
        String owner = Owner.of(auth);
        return Views.detail(books.get(owner, id), shelfNumbers(owner));
    }

    public record CopiesInput(int copies) {
    }

    private ResponseEntity<Views.BookDetail> added(String owner, BookService.Added a) {
        return ResponseEntity.status(a.created() ? HttpStatus.CREATED : HttpStatus.OK).body(Views.detail(a.book(), shelfNumbers(owner)));
    }

    @PostMapping("/books/isbn")
    public ResponseEntity<Views.BookDetail> addByIsbn(Authentication auth, @RequestBody AddByIsbn req) {
        String owner = Owner.of(auth);
        String isbn = Isbn.toIsbn13(req.isbn()).orElseThrow(() -> new IllegalArgumentException("Keine gültige ISBN"));
        BookMetadata m = metadata.byIsbn(isbn).orElseThrow(() -> new NotFoundException("Buch zu dieser ISBN"));
        return added(owner, books.addFromMetadata(owner, m, Boolean.TRUE.equals(req.anotherCopy())));
    }

    @PostMapping("/books")
    public ResponseEntity<Views.BookDetail> addManual(Authentication auth, @Valid @RequestBody BookInput in,
                                                      @RequestParam(defaultValue = "false") boolean anotherCopy) {
        String owner = Owner.of(auth);
        return added(owner, books.addManual(owner, in, anotherCopy));
    }

    @PostMapping("/books/{id}/copies")
    public Views.BookDetail copies(Authentication auth, @PathVariable UUID id, @RequestBody CopiesInput in) {
        String owner = Owner.of(auth);
        return Views.detail(books.setCopies(owner, id, in.copies()), shelfNumbers(owner));
    }

    @PutMapping("/books/{id}")
    public Views.BookDetail update(Authentication auth, @PathVariable UUID id, @Valid @RequestBody BookInput in) {
        String owner = Owner.of(auth);
        return Views.detail(books.update(owner, id, in), shelfNumbers(owner));
    }

    @DeleteMapping("/books/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(Authentication auth, @PathVariable UUID id) {
        books.delete(Owner.of(auth), id);
    }

    @GetMapping("/books/{id}/cover")
    public ResponseEntity<FileSystemResource> cover(Authentication auth, @PathVariable UUID id) {
        Book b = books.get(Owner.of(auth), id);
        var path = covers.path(b.getCoverFile()).map(covers::flat).orElseThrow(() -> new NotFoundException("Cover"));
        return CoverResponse.of(path, true);
    }

    @PutMapping(value = "/books/{id}/cover", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Views.BookDetail uploadCover(Authentication auth, @PathVariable UUID id, @RequestParam("image") MultipartFile image) throws IOException {
        String owner = Owner.of(auth);
        return Views.detail(books.replaceCover(owner, id, image.getBytes(), imageExt(image)), shelfNumbers(owner));
    }

    private static String imageExt(MultipartFile image) {
        String type = image.getContentType() == null ? "" : image.getContentType();
        if (!type.equals("image/jpeg") && !type.equals("image/png")) {
            throw new IllegalArgumentException("Nur JPEG oder PNG");
        }
        return type.endsWith("png") ? "png" : "jpg";
    }

        private static Book.Side side(String path) {
        return java.util.Arrays.stream(Book.Side.values()).filter(s -> s.path.equals(path)).findFirst()
                .orElseThrow(() -> new NotFoundException("Bild"));
    }

    @GetMapping("/books/{id}/{side:back|spine|edge-photo}")
    public ResponseEntity<FileSystemResource> photo(Authentication auth, @PathVariable UUID id, @PathVariable String side) {
        Book b = books.get(Owner.of(auth), id);
        Book.Side s = side(side);
        var path = covers.path(b.getPhoto(s));
        if (path.isEmpty() && s == Book.Side.EDGE) {
            path = covers.path(b.getCoverFile()).flatMap(covers::edge);
        }
        return CoverResponse.of(path.orElseThrow(() -> new NotFoundException("Bild")), true);
    }

    @PutMapping(value = "/books/{id}/{side:back|spine|edge-photo}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Views.BookDetail uploadPhoto(Authentication auth, @PathVariable UUID id, @PathVariable String side,
                                        @RequestParam("image") MultipartFile image) throws IOException {
        String owner = Owner.of(auth);
        String ext = imageExt(image);
        books.get(owner, id);
        limiter.face(CurrentUser.get().accountId());
        return Views.detail(books.replacePhoto(owner, id, side(side), image.getBytes(), ext), shelfNumbers(owner));
    }

    @DeleteMapping("/books/{id}/{side:back|spine|edge-photo}")
    public Views.BookDetail removePhoto(Authentication auth, @PathVariable UUID id, @PathVariable String side) {
        String owner = Owner.of(auth);
        return Views.detail(books.removePhoto(owner, id, side(side)), shelfNumbers(owner));
    }

    public record EdgeInput(String color) {
    }

    @PutMapping("/books/{id}/edge")
    public Views.BookDetail edge(Authentication auth, @PathVariable UUID id, @RequestBody EdgeInput in) {
        String owner = Owner.of(auth);
        return Views.detail(books.setEdgeColor(owner, id, in.color()), shelfNumbers(owner));
    }

    @GetMapping("/covers/{isbn}")
    public ResponseEntity<FileSystemResource> catalogCover(@PathVariable String isbn) {
        var path = covers.catalogCover(isbn).map(covers::flat).orElseThrow(() -> new NotFoundException("Cover"));
        return CoverResponse.of(path, false);
    }

    @GetMapping("/covers/{isbn}/edge")
    public ResponseEntity<FileSystemResource> catalogEdge(@PathVariable String isbn) {
        return CoverResponse.of(covers.catalogCover(isbn).flatMap(covers::edge).orElseThrow(() -> new NotFoundException("Schnitt")), false);
    }

    @GetMapping("/covers/google/{volumeId}")
    public ResponseEntity<FileSystemResource> googleCover(@PathVariable String volumeId) {
        var path = covers.googleCover(volumeId).map(covers::flat).orElseThrow(() -> new NotFoundException("Cover"));
        return CoverResponse.of(path, false);
    }

    /** Star averages for an edition; the shop links the page builds itself from the ISBN. */
    @GetMapping("/ratings")
    public List<de.raindancer118.shelved.metadata.Rating> ratings(@RequestParam String isbn, @RequestParam(required = false) String title,
                                                                  @RequestParam(required = false) String author) {
        return Isbn.toIsbn13(isbn).map(i -> ratings.ratings(i, title, author)).orElse(List.of());
    }

    /** "Hab ich das schon?" for a scanned barcode, plus catalogue data to add it right away. */
    @GetMapping("/lookup")
    public Lookup lookup(Authentication auth, @RequestParam String isbn) {
        String owner = Owner.of(auth);
        String isbn13 = Isbn.toIsbn13(isbn).orElseThrow(() -> new IllegalArgumentException("Keine gültige ISBN"));
        var numbers = shelfNumbers(owner);
        BookMetadata m = metadata.byIsbn(isbn13).orElse(null);
        var owned = books.findOwned(owner, isbn13, m == null ? null : m.title(), m == null || m.authors().isEmpty() ? null : m.authors().getFirst());
        return new Lookup(isbn13, owned.stream().map(b -> Views.summary(b, numbers)).toList(), m);
    }

    /** Catalogue search for adding a book by hand. */
    @GetMapping("/catalog")
    public List<BookMetadata> catalog(@RequestParam String title, @RequestParam(required = false) String author) {
        if (title.isBlank()) {
            return List.of();
        }
        return metadata.search(title, author, null).stream().limit(12).toList();
    }

    @PostMapping("/books/from-catalog")
    public ResponseEntity<Views.BookDetail> addFromCatalog(Authentication auth, @RequestBody BookMetadata m,
                                                           @RequestParam(defaultValue = "false") boolean anotherCopy) {
        String owner = Owner.of(auth);
        if (m.title() == null || m.title().isBlank()) {
            throw new IllegalArgumentException("Titel fehlt");
        }
        // prefer fresh data for ISBN-identified books instead of trusting the client copy
        BookMetadata data = m.isbn13() == null ? m : metadata.byIsbn(m.isbn13()).orElse(m);
        return added(owner, books.addFromMetadata(owner, data, anotherCopy));
    }
}
