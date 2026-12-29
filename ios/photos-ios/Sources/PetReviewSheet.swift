import SwiftUI
import TenshuSdk

// *"Are these the same pet?"* — one card (`photos-pets.md` PT-5a, §11.5), Compose's `PetReviewDialog`.
//
// ⚠⚠ Swift decides nothing (PIO-D2): which crops, which are ticked, whether *Same pet* is offered and
// every sentence are the shared `PetReview` / `PetReviewCopy`; each answer is a `CollectionsViewModel`
// call. This file lays them out.

struct PetReviewSheet: View {
    let review: PetReview
    let viewModel: CollectionsViewModel
    @State private var name = ""

    private let columns = [GridItem(.adaptive(minimum: 72), spacing: 8)]

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if !review.naming {
                        Text(PhotosWords.say(PetReviewCopy.shared.EXPLAINED))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    LazyVGrid(columns: columns, spacing: 8) {
                        // ⚠ While naming only the ticked crops: they are what the name goes on.
                        ForEach(shown, id: \.path) { cover in crop(cover) }
                    }
                    if review.naming {
                        TextField(PhotosWords.say(PetReviewCopy.shared.NAME_FIELD), text: $name)
                            .textFieldStyle(.roundedBorder)
                            .disabled(review.busy)
                            .accessibilityIdentifier("petReviewName")
                    }
                    if let failure = review.failure {
                        Text(PhotosWords.say(failure)).font(.footnote).foregroundStyle(.red)
                    }
                    actions
                }
                .padding(16)
            }
            .navigationTitle(PhotosWords.say(review.naming ? PetReviewCopy.shared.NAME_PROMPT : PetReviewCopy.shared.TITLE))
            .navigationBarTitleDisplayMode(.inline)
        }
        // ⚠ Keyed by the card: the next card starts with an empty field.
        .onChange(of: review.candidateId) { _ in name = "" }
        .interactiveDismissDisabled(review.busy)
        .accessibilityIdentifier("petReview")
    }

    private var shown: [FaceCover] {
        review.naming ? review.covers.filter { review.isTicked(path: $0.path) } : review.covers
    }

    private func crop(_ cover: FaceCover) -> some View {
        let ticked = review.isTicked(path: cover.path)
        return Button {
            viewModel.togglePetReviewPhoto(path: cover.path)
        } label: {
            ZStack(alignment: .bottomTrailing) {
                FaceCoverView(cover: cover, edge: 72).opacity(ticked ? 1 : 0.4)
                if !review.naming {
                    Image(systemName: ticked ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(Color.accentColor)
                        .background(Circle().fill(Color(uiColor: .systemBackground)))
                }
            }
        }
        .buttonStyle(.plain)
        .disabled(review.naming || review.busy)
        .accessibilityIdentifier("petReviewCrop")
        .accessibilityAddTraits(ticked ? .isSelected : [])
    }

    @ViewBuilder
    private var actions: some View {
        if review.naming {
            HStack {
                Button(PhotosWords.say(PetReviewCopy.shared.BACK)) { viewModel.cancelPetNaming() }
                    .disabled(review.busy)
                Spacer()
                Button(PhotosWords.say(PetReviewCopy.shared.SAVE)) { viewModel.namePetReview(name: name) }
                    .buttonStyle(.borderedProminent)
                    .disabled(review.busy || name.trimmingCharacters(in: .whitespaces).isEmpty)
            }
        } else {
            HStack {
                Button(PhotosWords.say(PetReviewCopy.shared.LATER)) { viewModel.closePetReview() }
                    .disabled(review.busy)
                Spacer()
                Button(PhotosWords.say(PetReviewCopy.shared.NOT_SAME)) { viewModel.notSamePet() }
                    .disabled(review.busy)
                Button(PhotosWords.say(PetReviewCopy.shared.SAME)) { viewModel.samePet() }
                    .buttonStyle(.borderedProminent)
                    .disabled(!review.canSayYes)
            }
        }
    }
}
