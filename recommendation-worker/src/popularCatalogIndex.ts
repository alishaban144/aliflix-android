/**
 * Zero-dependency, sub-millisecond in-memory edge-ngram / prefix index of major
 * movies, TV series, anime, franchises, and flagship 2025–2027 releases.
 *
 * Solves two fundamental TMDB limitations:
 *   1. TMDB `/search/multi` matches whole words only ("fant", "dun", "eben", "ody"
 *      return obscure noise instead of "Fantastic 4", "Dune", "Ebenezer", "The Odyssey").
 *   2. SymSpell must never "correct" a valid prefix of a real title (e.g. "eben" -> "ben").
 */

export interface PopularCatalogEntry {
  title: string;
  mediaType: 'movie' | 'tv';
  year?: string;
  priority: number; // higher = more iconic / trending
}

export interface PrefixHint {
  title: string;
  mediaType: 'movie' | 'tv';
  year?: string;
  priority: number;
  score: number;
  /** Shortest prefix expansion for TMDB search (e.g. "The Fantastic 4: First Steps" or "Dune"). */
  searchTerm: string;
}

const LEADING_ARTICLE = /^(?:the|an|a|der|die|das|le|la|les|el|los|las|il|lo|gli)\s+/;

function norm(value: string): string {
  return value
    .normalize('NFKD')
    .replace(/\p{M}+/gu, '')
    .toLowerCase()
    .replace(/['’‘`]/g, '')
    .replace(/&/g, ' and ')
    .replace(/[^\p{L}\p{N}]+/gu, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

function stripArt(value: string): string {
  return value.replace(LEADING_ARTICLE, '').trim();
}

// Curated high-priority global catalog + 2025–2027 tentpoles (~280 entries, < 20 KB).
const POPULAR_ENTRIES: PopularCatalogEntry[] = [
  // Flagship 2025–2027 releases & user-reported titles
  { title: 'The Fantastic 4: First Steps', mediaType: 'movie', year: '2025', priority: 100 },
  { title: 'Fantastic Beasts and Where to Find Them', mediaType: 'movie', year: '2016', priority: 95 },
  { title: 'Fantastic Beasts: The Crimes of Grindelwald', mediaType: 'movie', year: '2018', priority: 84 },
  { title: 'Fantastic Beasts: The Secrets of Dumbledore', mediaType: 'movie', year: '2022', priority: 82 },
  { title: 'Fantastic Four', mediaType: 'movie', year: '2005', priority: 85 },
  { title: 'Fantastic Mr. Fox', mediaType: 'movie', year: '2009', priority: 86 },
  { title: 'The Odyssey', mediaType: 'movie', year: '2026', priority: 100 },
  { title: 'Ebenezer', mediaType: 'movie', year: '2026', priority: 98 },
  { title: 'Harry Potter', mediaType: 'tv', year: '2026', priority: 100 },
  { title: "Harry Potter and the Philosopher's Stone", mediaType: 'movie', year: '2001', priority: 98 },
  { title: 'Harry Potter and the Chamber of Secrets', mediaType: 'movie', year: '2002', priority: 93 },
  { title: 'Harry Potter and the Prisoner of Azkaban', mediaType: 'movie', year: '2004', priority: 95 },
  { title: 'Harry Potter and the Goblet of Fire', mediaType: 'movie', year: '2005', priority: 93 },
  { title: 'Harry Potter and the Order of the Phoenix', mediaType: 'movie', year: '2007', priority: 91 },
  { title: 'Harry Potter and the Half-Blood Prince', mediaType: 'movie', year: '2009', priority: 90 },
  { title: 'Harry Potter and the Deathly Hallows: Part 1', mediaType: 'movie', year: '2010', priority: 92 },
  { title: 'Harry Potter and the Deathly Hallows: Part 2', mediaType: 'movie', year: '2011', priority: 94 },
  { title: 'Dune', mediaType: 'movie', year: '2021', priority: 100 },
  { title: 'Dune: Part Two', mediaType: 'movie', year: '2024', priority: 99 },
  { title: 'Dune: Part Three', mediaType: 'movie', year: '2026', priority: 97 },
  { title: 'Dune: Prophecy', mediaType: 'tv', year: '2024', priority: 85 },
  { title: 'Game of Thrones', mediaType: 'tv', year: '2011', priority: 100 },
  { title: 'House of the Dragon', mediaType: 'tv', year: '2022', priority: 96 },
  { title: 'A Knight of the Seven Kingdoms', mediaType: 'tv', year: '2026', priority: 91 },
  { title: 'The Big Bang Theory', mediaType: 'tv', year: '2007', priority: 98 },
  { title: 'How I Met Your Mother', mediaType: 'tv', year: '2005', priority: 97 },
  { title: 'How I Met Your Father', mediaType: 'tv', year: '2022', priority: 80 },
  { title: 'Young Sheldon', mediaType: 'tv', year: '2017', priority: 88 },
  { title: 'Avengers: Doomsday', mediaType: 'movie', year: '2026', priority: 99 },
  { title: 'Avengers: Secret Wars', mediaType: 'movie', year: '2027', priority: 97 },
  { title: 'Avengers: Endgame', mediaType: 'movie', year: '2019', priority: 99 },
  { title: 'Avengers: Infinity War', mediaType: 'movie', year: '2018', priority: 97 },
  { title: 'The Avengers', mediaType: 'movie', year: '2012', priority: 95 },
  { title: 'Spider-Man: Brand New Day', mediaType: 'movie', year: '2026', priority: 98 },
  { title: 'Spider-Man: No Way Home', mediaType: 'movie', year: '2021', priority: 97 },
  { title: 'Spider-Man: Across the Spider-Verse', mediaType: 'movie', year: '2023', priority: 95 },
  { title: 'Spider-Man: Into the Spider-Verse', mediaType: 'movie', year: '2018', priority: 95 },
  { title: 'Superman', mediaType: 'movie', year: '2025', priority: 96 },
  { title: 'The Batman', mediaType: 'movie', year: '2022', priority: 96 },
  { title: 'The Dark Knight', mediaType: 'movie', year: '2008', priority: 100 },
  { title: 'The Dark Knight Rises', mediaType: 'movie', year: '2012', priority: 94 },
  { title: 'Batman Begins', mediaType: 'movie', year: '2005', priority: 92 },
  { title: 'Avatar: Fire and Ash', mediaType: 'movie', year: '2025', priority: 95 },
  { title: 'Avatar: The Way of Water', mediaType: 'movie', year: '2022', priority: 95 },
  { title: 'Avatar', mediaType: 'movie', year: '2009', priority: 97 },
  { title: 'Project Hail Mary', mediaType: 'movie', year: '2026', priority: 92 },
  { title: 'Zootopia 2', mediaType: 'movie', year: '2025', priority: 90 },
  { title: 'Sinners', mediaType: 'movie', year: '2025', priority: 91 },
  { title: 'F1', mediaType: 'movie', year: '2025', priority: 92 },
  { title: 'Jurassic World Rebirth', mediaType: 'movie', year: '2025', priority: 90 },
  { title: 'Mission: Impossible - The Final Reckoning', mediaType: 'movie', year: '2025', priority: 91 },
  { title: 'Thunderbolts*', mediaType: 'movie', year: '2025', priority: 89 },
  { title: '28 Years Later', mediaType: 'movie', year: '2025', priority: 88 },
  { title: 'Weapons', mediaType: 'movie', year: '2025', priority: 87 },
  { title: 'Supergirl', mediaType: 'movie', year: '2026', priority: 88 },
  { title: 'Toy Story 5', mediaType: 'movie', year: '2026', priority: 89 },
  { title: 'Shrek 5', mediaType: 'movie', year: '2026', priority: 89 },

  // Iconic TV Series
  { title: 'Breaking Bad', mediaType: 'tv', year: '2008', priority: 100 },
  { title: 'Better Call Saul', mediaType: 'tv', year: '2015', priority: 97 },
  { title: 'Stranger Things', mediaType: 'tv', year: '2016', priority: 99 },
  { title: 'The Last of Us', mediaType: 'tv', year: '2023', priority: 96 },
  { title: 'Severance', mediaType: 'tv', year: '2022', priority: 96 },
  { title: 'Succession', mediaType: 'tv', year: '2018', priority: 94 },
  { title: 'The Sopranos', mediaType: 'tv', year: '1999', priority: 96 },
  { title: 'The Wire', mediaType: 'tv', year: '2002', priority: 95 },
  { title: 'Chernobyl', mediaType: 'tv', year: '2019', priority: 96 },
  { title: 'Dark', mediaType: 'tv', year: '2017', priority: 95 },
  { title: 'Friends', mediaType: 'tv', year: '1994', priority: 98 },
  { title: 'The Office', mediaType: 'tv', year: '2005', priority: 98 },
  { title: 'Brooklyn Nine-Nine', mediaType: 'tv', year: '2013', priority: 92 },
  { title: 'Modern Family', mediaType: 'tv', year: '2009', priority: 91 },
  { title: 'Seinfeld', mediaType: 'tv', year: '1989', priority: 92 },
  { title: 'Parks and Recreation', mediaType: 'tv', year: '2009', priority: 88 },
  { title: 'Community', mediaType: 'tv', year: '2009', priority: 87 },
  { title: 'Arrested Development', mediaType: 'tv', year: '2003', priority: 86 },
  { title: "It's Always Sunny in Philadelphia", mediaType: 'tv', year: '2005', priority: 89 },
  { title: 'Ted Lasso', mediaType: 'tv', year: '2020', priority: 92 },
  { title: 'The Bear', mediaType: 'tv', year: '2022', priority: 93 },
  { title: 'The White Lotus', mediaType: 'tv', year: '2021', priority: 92 },
  { title: 'Squid Game', mediaType: 'tv', year: '2021', priority: 98 },
  { title: 'Peaky Blinders', mediaType: 'tv', year: '2013', priority: 95 },
  { title: 'Prison Break', mediaType: 'tv', year: '2005', priority: 94 },
  { title: 'Sherlock', mediaType: 'tv', year: '2010', priority: 94 },
  { title: 'Dexter', mediaType: 'tv', year: '2006', priority: 94 },
  { title: 'True Detective', mediaType: 'tv', year: '2014', priority: 94 },
  { title: 'Fargo', mediaType: 'tv', year: '2014', priority: 91 },
  { title: 'Mindhunter', mediaType: 'tv', year: '2017', priority: 92 },
  { title: 'Narcos', mediaType: 'tv', year: '2015', priority: 92 },
  { title: 'Ozark', mediaType: 'tv', year: '2017', priority: 92 },
  { title: 'Black Mirror', mediaType: 'tv', year: '2011', priority: 94 },
  { title: 'Money Heist', mediaType: 'tv', year: '2017', priority: 94 },
  { title: 'Mr. Robot', mediaType: 'tv', year: '2015', priority: 92 },
  { title: 'Fallout', mediaType: 'tv', year: '2024', priority: 94 },
  { title: 'Silo', mediaType: 'tv', year: '2023', priority: 91 },
  { title: 'Shogun', mediaType: 'tv', year: '2024', priority: 94 },
  { title: 'The Boys', mediaType: 'tv', year: '2019', priority: 95 },
  { title: 'Invincible', mediaType: 'tv', year: '2021', priority: 92 },
  { title: 'Arcane', mediaType: 'tv', year: '2021', priority: 95 },
  { title: 'The Mandalorian', mediaType: 'tv', year: '2019', priority: 94 },
  { title: 'Andor', mediaType: 'tv', year: '2022', priority: 93 },
  { title: 'The Witcher', mediaType: 'tv', year: '2019', priority: 92 },
  { title: 'The Walking Dead', mediaType: 'tv', year: '2010', priority: 94 },
  { title: 'Vikings', mediaType: 'tv', year: '2013', priority: 92 },
  { title: 'House', mediaType: 'tv', year: '2004', priority: 93 },
  { title: 'Lost', mediaType: 'tv', year: '2004', priority: 93 },
  { title: 'Fringe', mediaType: 'tv', year: '2008', priority: 86 },
  { title: 'Supernatural', mediaType: 'tv', year: '2005', priority: 90 },
  { title: 'Westworld', mediaType: 'tv', year: '2016', priority: 90 },
  { title: 'Band of Brothers', mediaType: 'tv', year: '2001', priority: 94 },
  { title: 'Wednesday', mediaType: 'tv', year: '2022', priority: 94 },
  { title: 'Euphoria', mediaType: 'tv', year: '2019', priority: 91 },
  { title: 'Bridgerton', mediaType: 'tv', year: '2020', priority: 90 },
  { title: 'The Crown', mediaType: 'tv', year: '2016', priority: 91 },
  { title: 'Suits', mediaType: 'tv', year: '2011', priority: 92 },
  { title: 'Emily in Paris', mediaType: 'tv', year: '2020', priority: 87 },
  { title: 'Yellowstone', mediaType: 'tv', year: '2018', priority: 91 },
  { title: 'Reacher', mediaType: 'tv', year: '2022', priority: 90 },
  { title: 'Slow Horses', mediaType: 'tv', year: '2022', priority: 89 },
  { title: 'The Penguin', mediaType: 'tv', year: '2024', priority: 92 },
  { title: 'From', mediaType: 'tv', year: '2022', priority: 89 },
  { title: 'Alice in Borderland', mediaType: 'tv', year: '2020', priority: 89 },
  { title: 'Rick and Morty', mediaType: 'tv', year: '2013', priority: 93 },
  { title: 'The Simpsons', mediaType: 'tv', year: '1989', priority: 93 },
  { title: 'BoJack Horseman', mediaType: 'tv', year: '2014', priority: 90 },
  { title: 'Gravity Falls', mediaType: 'tv', year: '2012', priority: 89 },
  { title: 'Avatar: The Last Airbender', mediaType: 'tv', year: '2005', priority: 95 },
  { title: 'Doctor Who', mediaType: 'tv', year: '2005', priority: 90 },
  { title: 'The Mentalist', mediaType: 'tv', year: '2008', priority: 89 },
  { title: 'Criminal Minds', mediaType: 'tv', year: '2005', priority: 88 },
  { title: 'Grey\'s Anatomy', mediaType: 'tv', year: '2005', priority: 90 },
  { title: 'Fleabag', mediaType: 'tv', year: '2016', priority: 89 },
  { title: 'The Handmaid\'s Tale', mediaType: 'tv', year: '2017', priority: 89 },
  { title: 'Big Little Lies', mediaType: 'tv', year: '2017', priority: 87 },
  { title: 'Homeland', mediaType: 'tv', year: '2011', priority: 87 },
  { title: 'Hannibal', mediaType: 'tv', year: '2013', priority: 90 },
  { title: 'Mad Men', mediaType: 'tv', year: '2007', priority: 91 },
  { title: 'Boardwalk Empire', mediaType: 'tv', year: '2010', priority: 87 },
  { title: 'Twin Peaks', mediaType: 'tv', year: '1990', priority: 90 },
  { title: 'The X-Files', mediaType: 'tv', year: '1993', priority: 90 },
  { title: 'Scrubs', mediaType: 'tv', year: '2001', priority: 87 },
  { title: 'Two and a Half Men', mediaType: 'tv', year: '2003', priority: 86 },
  { title: 'The Vampire Diaries', mediaType: 'tv', year: '2009', priority: 88 },
  { title: 'Lucifer', mediaType: 'tv', year: '2016', priority: 89 },
  { title: 'The Blacklist', mediaType: 'tv', year: '2013', priority: 88 },
  { title: 'Cobra Kai', mediaType: 'tv', year: '2018', priority: 88 },
  { title: 'Yellowjackets', mediaType: 'tv', year: '2021', priority: 87 },
  { title: 'Abbott Elementary', mediaType: 'tv', year: '2021', priority: 85 },
  { title: 'Pluribus', mediaType: 'tv', year: '2025', priority: 87 },
  { title: 'And Just Like That...', mediaType: 'tv', year: '2021', priority: 80 },
  { title: 'The Pitt', mediaType: 'tv', year: '2025', priority: 88 },
  { title: 'Adolescence', mediaType: 'tv', year: '2025', priority: 89 },

  // Iconic Anime
  { title: 'Attack on Titan', mediaType: 'tv', year: '2013', priority: 97 },
  { title: 'One Piece', mediaType: 'tv', year: '1999', priority: 97 },
  { title: 'Naruto', mediaType: 'tv', year: '2002', priority: 95 },
  { title: 'Naruto Shippuden', mediaType: 'tv', year: '2007', priority: 94 },
  { title: 'Death Note', mediaType: 'tv', year: '2006', priority: 96 },
  { title: 'Jujutsu Kaisen', mediaType: 'tv', year: '2020', priority: 95 },
  { title: 'Demon Slayer', mediaType: 'tv', year: '2019', priority: 95 },
  { title: 'Solo Leveling', mediaType: 'tv', year: '2024', priority: 94 },
  { title: 'Fullmetal Alchemist: Brotherhood', mediaType: 'tv', year: '2009', priority: 95 },
  { title: 'Hunter x Hunter', mediaType: 'tv', year: '2011', priority: 93 },
  { title: 'Vinland Saga', mediaType: 'tv', year: '2019', priority: 92 },
  { title: 'Chainsaw Man', mediaType: 'tv', year: '2022', priority: 91 },
  { title: 'Frieren: Beyond Journey\'s End', mediaType: 'tv', year: '2023', priority: 93 },
  { title: 'One Punch Man', mediaType: 'tv', year: '2015', priority: 93 },
  { title: 'My Hero Academia', mediaType: 'tv', year: '2016', priority: 91 },
  { title: 'Bleach', mediaType: 'tv', year: '2004', priority: 91 },
  { title: 'Dragon Ball Z', mediaType: 'tv', year: '1989', priority: 94 },
  { title: 'Cowboy Bebop', mediaType: 'tv', year: '1998', priority: 92 },
  { title: 'Berserk', mediaType: 'tv', year: '1997', priority: 90 },
  { title: 'Steins;Gate', mediaType: 'tv', year: '2011', priority: 91 },
  { title: 'Monster', mediaType: 'tv', year: '2004', priority: 90 },
  { title: 'Dan Da Dan', mediaType: 'tv', year: '2024', priority: 89 },
  { title: 'Spirited Away', mediaType: 'movie', year: '2001', priority: 96 },
  { title: 'Princess Mononoke', mediaType: 'movie', year: '1997', priority: 92 },
  { title: 'Howl\'s Moving Castle', mediaType: 'movie', year: '2004', priority: 92 },
  { title: 'Your Name.', mediaType: 'movie', year: '2016', priority: 93 },
  { title: 'Akira', mediaType: 'movie', year: '1988', priority: 91 },

  // Iconic Movies
  { title: 'Interstellar', mediaType: 'movie', year: '2014', priority: 100 },
  { title: 'Inception', mediaType: 'movie', year: '2010', priority: 100 },
  { title: 'Oppenheimer', mediaType: 'movie', year: '2023', priority: 98 },
  { title: 'The Shawshank Redemption', mediaType: 'movie', year: '1994', priority: 99 },
  { title: 'The Godfather', mediaType: 'movie', year: '1972', priority: 99 },
  { title: 'The Godfather Part II', mediaType: 'movie', year: '1974', priority: 95 },
  { title: 'Pulp Fiction', mediaType: 'movie', year: '1994', priority: 98 },
  { title: 'Fight Club', mediaType: 'movie', year: '1999', priority: 98 },
  { title: 'Forrest Gump', mediaType: 'movie', year: '1994', priority: 98 },
  { title: 'The Matrix', mediaType: 'movie', year: '1999', priority: 99 },
  { title: 'The Lord of the Rings: The Fellowship of the Ring', mediaType: 'movie', year: '2001', priority: 99 },
  { title: 'The Lord of the Rings: The Two Towers', mediaType: 'movie', year: '2002', priority: 96 },
  { title: 'The Lord of the Rings: The Return of the King', mediaType: 'movie', year: '2003', priority: 98 },
  { title: 'The Hobbit: An Unexpected Journey', mediaType: 'movie', year: '2012', priority: 90 },
  { title: 'Star Wars', mediaType: 'movie', year: '1977', priority: 98 },
  { title: 'The Empire Strikes Back', mediaType: 'movie', year: '1980', priority: 96 },
  { title: 'Gladiator', mediaType: 'movie', year: '2000', priority: 96 },
  { title: 'Gladiator II', mediaType: 'movie', year: '2024', priority: 90 },
  { title: 'Titanic', mediaType: 'movie', year: '1997', priority: 98 },
  { title: 'Goodfellas', mediaType: 'movie', year: '1990', priority: 95 },
  { title: 'The Wolf of Wall Street', mediaType: 'movie', year: '2013', priority: 96 },
  { title: 'Se7en', mediaType: 'movie', year: '1995', priority: 96 },
  { title: 'The Silence of the Lambs', mediaType: 'movie', year: '1991', priority: 95 },
  { title: 'Shutter Island', mediaType: 'movie', year: '2010', priority: 95 },
  { title: 'The Prestige', mediaType: 'movie', year: '2006', priority: 95 },
  { title: 'Memento', mediaType: 'movie', year: '2000', priority: 93 },
  { title: 'Django Unchained', mediaType: 'movie', year: '2012', priority: 96 },
  { title: 'Inglourious Basterds', mediaType: 'movie', year: '2009', priority: 95 },
  { title: 'The Departed', mediaType: 'movie', year: '2006', priority: 94 },
  { title: 'Schindler\'s List', mediaType: 'movie', year: '1993', priority: 96 },
  { title: 'Saving Private Ryan', mediaType: 'movie', year: '1998', priority: 95 },
  { title: 'The Green Mile', mediaType: 'movie', year: '1999', priority: 95 },
  { title: 'Parasite', mediaType: 'movie', year: '2019', priority: 97 },
  { title: 'Oldboy', mediaType: 'movie', year: '2003', priority: 92 },
  { title: 'Whiplash', mediaType: 'movie', year: '2014', priority: 95 },
  { title: 'Arrival', mediaType: 'movie', year: '2016', priority: 94 },
  { title: 'Blade Runner 2049', mediaType: 'movie', year: '2017', priority: 95 },
  { title: 'Blade Runner', mediaType: 'movie', year: '1982', priority: 92 },
  { title: 'Joker', mediaType: 'movie', year: '2019', priority: 96 },
  { title: 'Barbie', mediaType: 'movie', year: '2023', priority: 95 },
  { title: 'Deadpool & Wolverine', mediaType: 'movie', year: '2024', priority: 95 },
  { title: 'Guardians of the Galaxy', mediaType: 'movie', year: '2014', priority: 94 },
  { title: 'Iron Man', mediaType: 'movie', year: '2008', priority: 95 },
  { title: 'Black Panther', mediaType: 'movie', year: '2018', priority: 94 },
  { title: 'Doctor Strange', mediaType: 'movie', year: '2016', priority: 92 },
  { title: 'Pirates of the Caribbean: The Curse of the Black Pearl', mediaType: 'movie', year: '2003', priority: 95 },
  { title: 'John Wick', mediaType: 'movie', year: '2014', priority: 94 },
  { title: 'Mad Max: Fury Road', mediaType: 'movie', year: '2015', priority: 94 },
  { title: 'Top Gun: Maverick', mediaType: 'movie', year: '2022', priority: 94 },
  { title: 'Jurassic Park', mediaType: 'movie', year: '1993', priority: 95 },
  { title: 'Back to the Future', mediaType: 'movie', year: '1985', priority: 95 },
  { title: 'The Truman Show', mediaType: 'movie', year: '1998', priority: 94 },
  { title: 'Eternal Sunshine of the Spotless Mind', mediaType: 'movie', year: '2004', priority: 93 },
  { title: 'Prisoners', mediaType: 'movie', year: '2013', priority: 93 },
  { title: 'Sicario', mediaType: 'movie', year: '2015', priority: 91 },
  { title: 'Zodiac', mediaType: 'movie', year: '2007', priority: 91 },
  { title: 'No Country for Old Men', mediaType: 'movie', year: '2007', priority: 94 },
  { title: 'There Will Be Blood', mediaType: 'movie', year: '2007', priority: 92 },
  { title: 'The Shining', mediaType: 'movie', year: '1980', priority: 94 },
  { title: 'Alien', mediaType: 'movie', year: '1979', priority: 94 },
  { title: 'Aliens', mediaType: 'movie', year: '1986', priority: 92 },
  { title: 'The Thing', mediaType: 'movie', year: '1982', priority: 91 },
  { title: 'Terminator 2: Judgment Day', mediaType: 'movie', year: '1991', priority: 94 },
  { title: 'Get Out', mediaType: 'movie', year: '2017', priority: 93 },
  { title: 'Hereditary', mediaType: 'movie', year: '2018', priority: 91 },
  { title: 'Midsommar', mediaType: 'movie', year: '2019', priority: 90 },
  { title: 'The Conjuring', mediaType: 'movie', year: '2013', priority: 91 },
  { title: 'Scream', mediaType: 'movie', year: '1996', priority: 90 },
  { title: 'The Substance', mediaType: 'movie', year: '2024', priority: 91 },
  { title: 'Everything Everywhere All at Once', mediaType: 'movie', year: '2022', priority: 94 },
  { title: 'Poor Things', mediaType: 'movie', year: '2023', priority: 90 },
  { title: 'The Brutalist', mediaType: 'movie', year: '2024', priority: 89 },
  { title: 'Anora', mediaType: 'movie', year: '2024', priority: 90 },
  { title: 'Wicked', mediaType: 'movie', year: '2024', priority: 92 },
  { title: 'Inside Out 2', mediaType: 'movie', year: '2024', priority: 93 },
  { title: 'The Lion King', mediaType: 'movie', year: '1994', priority: 95 },
  { title: 'Toy Story', mediaType: 'movie', year: '1995', priority: 95 },
  { title: 'Finding Nemo', mediaType: 'movie', year: '2003', priority: 94 },
  { title: 'Shrek', mediaType: 'movie', year: '2001', priority: 93 },
  { title: 'WALL·E', mediaType: 'movie', year: '2008', priority: 94 },
  { title: 'Ratatouille', mediaType: 'movie', year: '2007', priority: 93 },
  { title: 'Coco', mediaType: 'movie', year: '2017', priority: 93 },
  { title: 'Coraline', mediaType: 'movie', year: '2009', priority: 92 },
  { title: 'The Wild Robot', mediaType: 'movie', year: '2024', priority: 90 },
  { title: 'The Hunger Games', mediaType: 'movie', year: '2012', priority: 93 },
  { title: 'Twilight', mediaType: 'movie', year: '2008', priority: 90 },
  { title: 'Fast & Furious', mediaType: 'movie', year: '2009', priority: 91 },
  { title: 'Skyfall', mediaType: 'movie', year: '2012', priority: 92 },
  { title: 'Casino Royale', mediaType: 'movie', year: '2006', priority: 92 },
  { title: 'The Social Network', mediaType: 'movie', year: '2010', priority: 93 },
  { title: 'Catch Me If You Can', mediaType: 'movie', year: '2002', priority: 93 },
  { title: 'Good Will Hunting', mediaType: 'movie', year: '1997', priority: 93 },
  { title: 'Dead Poets Society', mediaType: 'movie', year: '1989', priority: 92 },
  { title: 'Heat', mediaType: 'movie', year: '1995', priority: 92 },
  { title: 'Drive', mediaType: 'movie', year: '2011', priority: 92 },
  { title: 'Nightcrawler', mediaType: 'movie', year: '2014', priority: 91 },
  { title: 'La La Land', mediaType: 'movie', year: '2016', priority: 93 },
  { title: '2001: A Space Odyssey', mediaType: 'movie', year: '1968', priority: 93 },
  { title: 'Scarface', mediaType: 'movie', year: '1983', priority: 92 },
  { title: 'Taxi Driver', mediaType: 'movie', year: '1976', priority: 93 },
  { title: 'RRR', mediaType: 'movie', year: '2022', priority: 90 },
  { title: 'The Intouchables', mediaType: 'movie', year: '2011', priority: 92 },
  { title: 'City of God', mediaType: 'movie', year: '2002', priority: 92 },
  { title: 'Incendies', mediaType: 'movie', year: '2010', priority: 90 },
];

interface IndexedEntry {
  entry: PopularCatalogEntry;
  normalized: string;
  stripped: string;
  compact: string;
  words: string[];
  acronym: string;
}

let indexed: IndexedEntry[] | null = null;
const knownWords = new Set<string>();
const wordPrefixSet = new Set<string>();

function addWordPrefixes(word: string): void {
  if (word.length < 3 || /^\d+$/.test(word)) return;
  knownWords.add(word);
  for (let len = 3; len < word.length; len++) {
    wordPrefixSet.add(word.slice(0, len));
  }
}

function ensureIndex(): IndexedEntry[] {
  if (indexed) return indexed;
  indexed = POPULAR_ENTRIES.map(entry => {
    const normalized = norm(entry.title);
    const stripped = stripArt(normalized);
    const compact = stripped.replace(/\s+/g, '');
    const words = stripped.split(' ').filter(Boolean);
    for (const w of words) addWordPrefixes(w);
    const acronym = words.length >= 2 ? words.map(w => w[0]).join('') : '';
    return { entry, normalized, stripped, compact, words, acronym };
  });
  return indexed;
}

export function seedDynamicCatalogWords(titles: string[]): void {
  ensureIndex();
  for (const raw of titles) {
    if (!raw) continue;
    const words = norm(raw).split(' ').filter(Boolean);
    for (const w of words) addWordPrefixes(w);
  }
}

/** True when `token` (len >= 3) is an exact valid prefix of a real movie/TV title word. */
export function isKnownWordPrefix(token: string): boolean {
  if (!token || token.length < 3) return false;
  ensureIndex();
  const clean = norm(token).replace(/\s+/g, '');
  if (clean.length < 3) return false;
  return wordPrefixSet.has(clean) || knownWords.has(clean);
}

/**
 * Predict top matching popular/recent titles for partial prefixes (from 1 char!),
 * multi-word prefixes, acronyms, and word-start substrings.
 */
export function predictPrefixMatches(
  rawQuery: string,
  filter: 'all' | 'movie' | 'tv' | 'person' = 'all',
  limit = 6,
): PrefixHint[] {
  if (filter === 'person') return [];
  const qNorm = norm(rawQuery);
  if (!qNorm) return [];
  const qStripped = stripArt(qNorm);
  const qCompact = qStripped.replace(/\s+/g, '');
  const qTokens = qStripped.split(' ').filter(Boolean);
  const list = ensureIndex();
  const hits: PrefixHint[] = [];

  for (const item of list) {
    if (filter !== 'all' && item.entry.mediaType !== filter) continue;
    let textScore = 0;

    if (item.normalized === qNorm || item.stripped === qStripped || item.compact === qCompact) {
      textScore = 1.0;
    } else if (item.stripped.startsWith(qStripped) || item.normalized.startsWith(qNorm)) {
      textScore = 0.96 + Math.min(0.03, (qStripped.length / Math.max(1, item.stripped.length)) * 0.03);
    } else if (qCompact.length >= 2 && item.compact.startsWith(qCompact)) {
      textScore = 0.92;
    } else if (qCompact.length >= 2 && item.acronym === qCompact) {
      textScore = 0.91;
    } else if (qTokens.length >= 1 && qStripped.length >= 2) {
      // Every query token must match as a prefix of a distinct word in order (or any order for multi-word)
      let allMatch = true;
      let sum = 0;
      for (const qt of qTokens) {
        const hit = item.words.find(w => w === qt || (qt.length >= 2 && w.startsWith(qt)));
        if (!hit) { allMatch = false; break; }
        sum += hit === qt ? 1.0 : 0.90;
      }
      if (allMatch) {
        const startsWithFirst = item.words[0]?.startsWith(qTokens[0]) ? 0.05 : 0;
        textScore = Math.min(0.94, (sum / qTokens.length) * 0.88 + startsWithFirst);
      }
    }

    if (textScore <= 0) continue;
    const score = textScore * 1_000 + item.entry.priority * 2.5;
    // Choose a clean TMDB expansion term: exact full title before colon if long
    const searchTerm = item.entry.title.split(/\s*[:\-–—]\s*/, 1)[0]?.trim() || item.entry.title;
    hits.push({
      title: item.entry.title,
      mediaType: item.entry.mediaType,
      year: item.entry.year,
      priority: item.entry.priority,
      score,
      searchTerm,
    });
  }

  return hits
    .sort((a, b) => b.score - a.score || b.priority - a.priority || a.title.localeCompare(b.title))
    .filter((hit, idx, arr) => arr.findIndex(o => o.title.toLowerCase() === hit.title.toLowerCase()) === idx)
    .slice(0, limit);
}
